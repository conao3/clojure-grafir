(ns ^:no-doc grafir.exec.support
  "Telemetry, error masking, and type and value helpers shared by the read and
   mutation executors."
  (:require
    [grafir.adapter :as adapter]
    [grafir.error :as error]
    [grafir.gql.coerce :as coerce]
    [grafir.schema.core :as schema]))


(set! *warn-on-reflection* true)


(defn emit!
  [on-event event-map]
  (when (fn? on-event)
    (try
      (on-event event-map)
      (catch Throwable t
        (error/rethrow-if-fatal! t)
        nil))))


(defn mask-exception
  "The safe GraphQL error map of an exception thrown while running step."
  [ectx ^Throwable t path step]
  (error/format-field-error (:on-error ectx) t path (:step/id step)))


;; ---------------------------------------------------------------------------
;; Type & Value Helpers
;; ---------------------------------------------------------------------------

(defn type-matches-condition?
  [all-types concrete-type-kw condition-kw]
  (or (nil? condition-kw)
      (= concrete-type-kw condition-kw)
      (let [cond-def (get all-types condition-kw)
            tdef (get all-types concrete-type-kw)]
        (case (:kind cond-def)
          :interface (contains? (set (:interfaces tdef)) condition-kw)
          :union (contains? (set (:members cond-def)) concrete-type-kw)
          false))))


(defn resolve-concrete-type
  [all-types ctx abstract-type-kw value]
  (let [tdef (get all-types abstract-type-kw)]
    (if (= :object (:kind tdef))
      abstract-type-kw
      (let [resolved (cond
                       (fn? (:resolve-type tdef))
                       ((:resolve-type tdef) ctx value)

                       (and (map? value) (some? (:__typename value)))
                       (:__typename value)

                       (and (map? value) (some? (:grafir/type value)))
                       (:grafir/type value)

                       (some? (:type (meta value)))
                       (:type (meta value))

                       :else nil)
            candidate (cond
                        (keyword? resolved) resolved
                        (and (string? resolved) (seq resolved)) (keyword resolved)
                        (symbol? resolved) (keyword (name resolved))
                        :else nil)
            cdef (when candidate (get all-types candidate))]
        (when (and candidate
                   (= :object (:kind cdef))
                   (type-matches-condition? all-types candidate abstract-type-kw))
          candidate)))))


(defn unwrap-resolver-result
  "Extracts [value ctx-updates] from a resolver return value.
   Supports both {:grafir/value v :grafir/ctx-updates m} and metadata ^{:grafir/ctx-updates m}."
  [res]
  (cond
    (and (map? res) (contains? res :grafir/value))
    [(:grafir/value res) (:grafir/ctx-updates res)]

    (and (instance? clojure.lang.IObj res)
         (some? (:grafir/ctx-updates (meta res))))
    [res (:grafir/ctx-updates (meta res))]

    :else
    [res nil]))


(defn unwrap-non-null
  [type-expr]
  (if (schema/non-null-type? type-expr)
    (second type-expr)
    type-expr))


(defn serialize-leaf
  [compiled-schema all-types named-type-kw value]
  (if (nil? value)
    nil
    (let [tdef (get all-types named-type-kw)]
      (case (:kind tdef)
        :scalar
        (coerce/serialize-scalar compiled-schema named-type-kw value)

        :enum
        (let [s (cond
                  (keyword? value) (name value)
                  (string? value) value
                  :else (throw (ex-info (str "Invalid enum output value for " (name named-type-kw))
                                        {:grafir/error-kind :serialization})))
              valid (into #{} (map (comp name :name)) (:values tdef))]
          (if (contains? valid s)
            s
            (throw (ex-info (str "Invalid enum value '" s "' for " (name named-type-kw))
                            {:grafir/error-kind :serialization}))))

        value))))


(defn- default-field-lookup
  [parent-val field-kw]
  (when (map? parent-val)
    (if (contains? parent-val field-kw)
      (get parent-val field-kw)
      (get parent-val (name field-kw)))))


(defn lookup-field-value
  "Reads a plain field value from parent-val, delegating to the field's
   adapter when it implements grafir.adapter/FieldValueAdapter."
  [ectx field-def parent-type field-kw parent-val]
  (if-let [adp (when field-def (get (:field-readers ectx) (:adapter field-def)))]
    (adapter/read-field-value adp {:field-name field-kw
                                   :field-def field-def
                                   :parent-type parent-type
                                   :parent-type-def (get (:all-types ectx) parent-type)}
                              parent-val)
    (default-field-lookup parent-val field-kw)))


(defn batch-parent-key-value
  "Returns the key of parent-val in an adapter batch result raw-res. The plain
   value under pk-field wins when raw-res contains it. Otherwise, when
   pk-field is a field of parent-type whose adapter (or the parent type's
   adapter) implements grafir.adapter/FieldValueAdapter, the key is read
   through read-field-value, so aliased keys in raw records resolve too."
  [ectx raw-res parent-type pk-field parent-val]
  (let [plain (get parent-val pk-field)]
    (if (contains? raw-res plain)
      plain
      (let [type-def (get (:all-types ectx) parent-type)
            field-def (get-in type-def [:fields pk-field])
            adp (when field-def
                  (get (:field-readers ectx) (or (:adapter field-def) (:adapter type-def))))]
        (if adp
          (adapter/read-field-value adp {:field-name pk-field
                                         :field-def field-def
                                         :parent-type parent-type
                                         :parent-type-def type-def}
                                    parent-val)
          plain)))))


(defn lookup-schema-field-def
  [all-types concrete-type-kw sf]
  (or (get-in all-types [concrete-type-kw :fields (:field-name sf)])
      (get-in all-types [(:parent-type sf) :fields (:field-name sf)])))
