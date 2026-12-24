(ns ^:no-doc grafir.pg.sql.cursor
  "Keyset pagination cursor encoding and validation."
  (:require
    [clojure.data.json :as json]
    [grafir.error :as error])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.time
      Instant
      LocalDate
      OffsetDateTime)
    (java.util
      Base64
      UUID)))


(set! *warn-on-reflection* true)


(defn- cursor-json-value
  [v]
  (cond
    (instance? UUID v) (str v)
    (instance? Instant v) (str v)
    (instance? OffsetDateTime v) (str v)
    (instance? LocalDate v) (str v)
    (keyword? v) (name v)
    (instance? BigDecimal v) (.toPlainString ^BigDecimal v)
    :else v))


(defn encode-cursor
  "Encodes a keyset pagination cursor map (e.g. {:v sort-val :pk pk-val}) into
   an opaque URL-safe Base64 string."
  [cursor-map]
  (when-not (map? cursor-map)
    (throw (ex-info (str "Cursor must be a map, got: " (pr-str cursor-map))
                    {:grafir/error :invalid-cursor
                     :cursor cursor-map})))
  (let [payload (into {} (map (fn [[k v]] [(name k) (cursor-json-value v)])) cursor-map)
        ^String json-str (json/write-str payload)
        bytes (.getBytes json-str StandardCharsets/UTF_8)]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes)))


(def default-max-cursor-length
  "Default upper bound on encoded Base64 cursor string length."
  4096)


(defn cursor-scalar?
  [v]
  (and (some? v)
       (not (coll? v))
       (not (.isArray (class v)))))


(defn decode-cursor
  "Decodes a URL-safe Base64 cursor string back into a Clojure map with keyword keys.
   Throws a public BAD_USER_INPUT ex-info on malformed cursor input."
  [cursor-str]
  (when-not (and (string? cursor-str) (seq cursor-str))
    (throw (error/bad-user-input "Invalid cursor: expected non-empty string"
                                 :invalid-cursor {})))
  (when (> (.length ^String cursor-str) default-max-cursor-length)
    (throw (error/bad-user-input (str "Invalid cursor: exceeds maximum length of " default-max-cursor-length)
                                 :invalid-cursor {:max-cursor-length default-max-cursor-length})))
  (try
    (let [bytes (.decode (Base64/getUrlDecoder) ^String cursor-str)
          s (String. bytes StandardCharsets/UTF_8)
          parsed (json/read-str s :key-fn keyword)]
      (when-not (map? parsed)
        (throw (error/bad-user-input "Invalid cursor payload: expected JSON object"
                                     :invalid-cursor {})))
      parsed)
    (catch clojure.lang.ExceptionInfo e
      (throw e))
    (catch Exception e
      (throw (error/bad-user-input "Malformed pagination cursor" :invalid-cursor {} e)))))
