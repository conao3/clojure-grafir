(ns ^:no-doc grafir.pg.sql.value
  "Encoding of client-supplied values as PostgreSQL parameters."
  (:require
    [grafir.error :as error]
    [grafir.pg.types :as types]))


(set! *warn-on-reflection* true)


(def op->sql
  {:= "="
   :!= "<>"
   :< "<"
   :<= "<="
   :> ">"
   :>= ">="
   :ilike "ILIKE"})


(defn encode-user-value
  "Encodes a client-supplied value, turning encoding failures into a public
   BAD_USER_INPUT error tagged with error-kw."
  [pg-type v error-kw]
  (if (and pg-type (some? v))
    (try
      (types/encode-param pg-type v)
      (catch Exception e
        (throw (error/bad-user-input (str "Invalid value " (pr-str v) " for PostgreSQL type " (pr-str pg-type))
                                     error-kw {} e))))
    v))


(defn maybe-encode
  [pg-type v]
  (if (and pg-type (some? v))
    (types/encode-param pg-type v)
    v))


(defn map-get
  [m k]
  (if (contains? m k) (get m k) (get m (name k))))
