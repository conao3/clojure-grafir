(ns grafir.pg.types
  "PostgreSQL type mapping, safe SQL identifier validation, parameter encoding,
   and typed JDBC row decoding.

   All SQL identifiers are strictly validated against ^[a-zA-Z_][a-zA-Z0-9_]*$
   and double-quoted. Unknown PostgreSQL types are rejected at compile time.

   Custom PostgreSQL types (or overrides of built-in encoders and decoders)
   are registered through *type-mappers*, a map bound by grafir.pg.adapter from
   the adapter's :type-mappers option:

   {:money {:sql \"money\" :encode f :decode f :to-string f :graphql :String}}"
  (:require
    [clojure.data.json :as json])
  (:import
    (java.sql
      Array
      Connection
      Timestamp)
    (java.time
      Instant
      LocalDate
      OffsetDateTime
      ZoneOffset)
    (java.util
      Date
      UUID)
    (org.postgresql.util
      PGobject)))


(set! *warn-on-reflection* true)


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
          :graphql :String}
   :int2 {:sql "int2"
          :array-elem "int2"
          :graphql :Int}
   :float4 {:sql "float4"
            :array-elem "float4"
            :graphql :Float}
   :date {:sql "date"
          :array-elem "date"
          :graphql :String}
   :citext {:sql "citext"
            :array-elem "citext"
            :graphql :String}
   :inet {:sql "inet"
          :array-elem "inet"
          :graphql :String}
   :float8 {:sql "float8"
            :array-elem "float8"
            :graphql :Float}
   :bool {:sql "bool"
          :array-elem "bool"
          :graphql :Boolean}})


(def ^:dynamic *type-mappers*
  "Custom PostgreSQL type mappers ({type-kw {:sql ... :encode ... :decode ...}})
   active for the current adapter call. Bound by grafir.pg.adapter."
  nil)


(defn- type-mapper
  [pg-type]
  (when (keyword? pg-type)
    (get *type-mappers* pg-type)))


(defn- scalar-entry
  [pg-type]
  (merge (get scalar-pg-types pg-type) (type-mapper pg-type)))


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
    (if (or (contains? scalar-pg-types pg-type)
            (some? (type-mapper pg-type)))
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
    (:sql (scalar-entry pg-type))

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
    (let [entry (scalar-entry elem-type)]
      (or (:array-elem entry) (:sql entry)))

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
    (or (:graphql (scalar-entry pg-type)) :String)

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


(defn- ->local-date
  [v]
  (cond
    (instance? LocalDate v) v
    (instance? java.sql.Date v) (.toLocalDate ^java.sql.Date v)
    (instance? OffsetDateTime v) (.toLocalDate ^OffsetDateTime v)
    (string? v) (try
                  (LocalDate/parse ^String v)
                  (catch Exception e
                    (throw (ex-info (str "Invalid date value: " (pr-str v))
                                    {:grafir/error :invalid-pg-value
                                     :pg-type :date
                                     :value v}
                                    e))))
    :else (throw (ex-info (str "Expected LocalDate or ISO-8601 date string, got: " (pr-str v))
                          {:grafir/error :invalid-pg-value
                           :pg-type :date
                           :value v}))))


(defn- ->pg-object
  "Wraps a string value in a PGobject of the given PostgreSQL type so the
   server compares it with that type's operators (for example case-insensitive
   citext equality) instead of varchar."
  [^String type-name v]
  (if (instance? PGobject v)
    v
    (doto (PGobject.)
      (.setType type-name)
      (.setValue (str v)))))


(defn- pg-object-value
  [v]
  (if (instance? PGobject v)
    (.getValue ^PGobject v)
    (str v)))


(defn- ->integral
  [pg-type v]
  (cond
    (integer? v) (long v)
    (string? v) (try
                  (Long/parseLong ^String v)
                  (catch NumberFormatException e
                    (throw (ex-info (str "Invalid integer value: " (pr-str v))
                                    {:grafir/error :invalid-pg-value
                                     :pg-type pg-type
                                     :value v}
                                    e))))
    :else (throw (ex-info (str "Expected integer value, got: " (pr-str v))
                          {:grafir/error :invalid-pg-value
                           :pg-type pg-type
                           :value v}))))


(defn- ->decimal
  [v]
  (try
    (bigdec v)
    (catch Exception e
      (throw (ex-info (str "Invalid numeric value: " (pr-str v))
                      {:grafir/error :invalid-pg-value
                       :pg-type :numeric
                       :value v}
                      e)))))


(defn- ->double
  [pg-type v]
  (cond
    (number? v) (double v)
    (string? v) (try
                  (Double/parseDouble ^String v)
                  (catch NumberFormatException e
                    (throw (ex-info (str "Invalid float value: " (pr-str v))
                                    {:grafir/error :invalid-pg-value
                                     :pg-type pg-type
                                     :value v}
                                    e))))
    :else (throw (ex-info (str "Expected number, got: " (pr-str v))
                          {:grafir/error :invalid-pg-value
                           :pg-type pg-type
                           :value v}))))


(defn- encode-scalar
  [pg-type value]
  (if-let [enc (:encode (type-mapper pg-type))]
    (enc value)
    (case pg-type
      :uuid (->uuid value)
      :timestamptz (->offset-date-time value)
      :numeric (->decimal value)
      :jsonb (->pg-jsonb value)
      (:text :varchar) (str value)
      :citext (->pg-object "citext" value)
      :inet (->pg-object "inet" value)
      :date (->local-date value)
      :int2 (short (->integral :int2 value))
      :int4 (int (->integral :int4 value))
      :int8 (->integral :int8 value)
      :float4 (float (->double :float4 value))
      :float8 (->double :float8 value)
      :bool (if (boolean? value)
              value
              (throw (ex-info (str "Expected boolean value, got: " (pr-str value))
                              {:grafir/error :invalid-pg-value
                               :pg-type :bool
                               :value value})))
      value)))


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
       (encode-scalar pg-type value)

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
                                              :else (let [v (encode-param conn elem-type e)]
                                                      (if (instance? PGobject v)
                                                        (.getValue ^PGobject v)
                                                        v))))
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


(defn- decode-scalar
  [pg-type value]
  (if-let [dec (:decode (type-mapper pg-type))]
    (dec value)
    (case pg-type
      :uuid (->uuid value)
      :timestamptz (->instant value)
      :numeric (if (instance? BigDecimal value) value (->decimal value))
      :jsonb (let [raw (cond
                         (instance? PGobject value) (.getValue ^PGobject value)
                         (string? value) value
                         :else nil)]
               (if (some? raw)
                 (json/read-str raw :key-fn keyword)
                 value))
      (:text :varchar) (str value)
      (:citext :inet) (pg-object-value value)
      :date (->local-date value)
      (:int2 :int4 :int8) (->integral pg-type value)
      (:float4 :float8) (->double pg-type value)
      :bool (boolean value)
      (if (instance? PGobject value)
        (.getValue ^PGobject value)
        value))))


(defn decode-value
  "Decodes a single JDBC column value into a typed Clojure value according to pg-type.
   Never passes through raw JSON strings or PGobject instances."
  [pg-type value]
  (validate-pg-type! pg-type)
  (if (nil? value)
    nil
    (cond
      (keyword? pg-type)
      (decode-scalar pg-type value)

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
                        (instance? Array value) (seq (object-array (.getArray ^Array value)))
                        (.isArray (.getClass ^Object value)) (seq (object-array value))
                        (sequential? value) value
                        :else (throw (ex-info (str "Expected SQL Array or sequential value, got: " (pr-str value))
                                              {:grafir/error :invalid-pg-value
                                               :pg-type pg-type
                                               :value value})))]
        (mapv #(decode-value elem-type %) raw-elems)))))


(defn raw-db-value?
  "Returns true if v is a raw JDBC driver value (PGobject, java.sql.Array,
   java.sql.Timestamp, or java.sql.Date) that still needs decoding."
  [v]
  (or (instance? PGobject v)
      (instance? Array v)
      (instance? Timestamp v)
      (instance? java.sql.Date v)))


(defn- string-output
  [pg-type v]
  (let [to-string (:to-string (type-mapper pg-type))]
    (cond
      (string? v) v
      (some? to-string) (to-string v)
      (= :jsonb pg-type) (json/write-str v)
      (instance? BigDecimal v) (.toPlainString ^BigDecimal v)
      (keyword? v) (name v)
      :else (str v))))


(defn adapt-output
  "Adapts a decoded value for the GraphQL named type it is bound to. Values
   bound to the built-in :String or :ID scalars are rendered as strings
   (ISO-8601 for timestamptz and date, JSON text for jsonb, decimal text for
   int8 and numeric), so they never fail built-in scalar serialization.
   Values bound to any other scalar (for example :DateTime or :JSON custom
   scalars) keep their typed representation."
  [pg-type gql-named-type v]
  (cond
    (nil? v) nil
    (not (contains? #{:String :ID} gql-named-type)) v

    (and (vector? pg-type) (= :array (first pg-type)) (sequential? v))
    (mapv #(adapt-output (second pg-type) gql-named-type %) v)

    :else (string-output pg-type v)))


(defn decoded-row?
  "Returns true if row was produced by decode-row."
  [row]
  (true? (::decoded (meta row))))


(defn validate-type-mappers!
  "Validates custom :type-mappers ({type-kw {:sql ... :encode ... :decode ...}})
   at adapter creation time. SQL type names must be safe identifiers because
   they are interpolated into casts."
  [mappers]
  (when (some? mappers)
    (when-not (map? mappers)
      (throw (ex-info ":type-mappers must be a map"
                      {:grafir/error :invalid-type-mapper})))
    (doseq [[k m] mappers]
      (when-not (and (keyword? k) (nil? (namespace k)))
        (throw (ex-info (str "Invalid :type-mappers key: " (pr-str k))
                        {:grafir/error :invalid-type-mapper
                         :pg-type k})))
      (when-not (map? m)
        (throw (ex-info (str "Invalid type mapper for " k)
                        {:grafir/error :invalid-type-mapper
                         :pg-type k})))
      (when-not (or (contains? scalar-pg-types k) (some? (:sql m)))
        (throw (ex-info (str "Custom type mapper " k " requires :sql")
                        {:grafir/error :invalid-type-mapper
                         :pg-type k})))
      (doseq [ik [:sql :array-elem]]
        (when (some? (get m ik))
          (validate-ident! (get m ik))))
      (doseq [fk [:encode :decode :to-string]]
        (when (and (some? (get m fk)) (not (fn? (get m fk))))
          (throw (ex-info (str "Type mapper " k " option " fk " must be a function")
                          {:grafir/error :invalid-type-mapper
                           :pg-type k}))))
      (when (and (some? (:graphql m)) (not (keyword? (:graphql m))))
        (throw (ex-info (str "Type mapper " k " option :graphql must be a keyword")
                        {:grafir/error :invalid-type-mapper
                         :pg-type k})))))
  mappers)


(defn decode-row
  "Decodes a JDBC result row map into a plain Clojure map with typed values
   according to field-type-map ({field-kw pg-type}). The result carries
   metadata marking it as decoded (see decoded-row?)."
  [row field-type-map]
  (when (some? row)
    (with-meta
      (reduce-kv
        (fn [acc k v]
          (if-let [pg-type (get field-type-map k)]
            (assoc acc k (decode-value pg-type v))
            (assoc acc k v)))
        {}
        row)
      {::decoded true})))
