(ns grafir.generics
  (:require
    [clojure.string :as str]))


(set! *warn-on-reflection* true)


(defn- type-name?
  [value]
  (and (keyword? value)
       (nil? (namespace value))
       (boolean (re-matches #"[_A-Za-z][_0-9A-Za-z]*" (name value)))
       (not (str/starts-with? (name value) "__"))))


(defrecord ^:private BusinessError
  [type payload rollback?])


(defn business-error
  "Returns a typed business error from a resolver. The field must declare type
   in :errors or [:result Success Errors]. Set :rollback? to true to roll back
   a root mutation's transaction while returning the selected error fields."
  ([type payload] (business-error type payload {}))
  ([type payload {:keys [rollback?] :or {rollback? false}}]
   (when-not (and (type-name? type) (map? payload) (boolean? rollback?))
     (throw (ex-info "Business error requires a GraphQL type, a payload map, and a boolean :rollback?"
                     {:grafir/error :invalid-business-error :type type})))
   (->BusinessError type payload rollback?)))


(defn business-error?
  "Returns true for a typed business error awaiting normalization."
  [value]
  (instance? BusinessError value))


(defn- resolve-value
  [{:keys [success errors] :as result} type-expr limit value]
  (cond
    (and (vector? type-expr) (= :non-null (first type-expr)))
    (resolve-value result (second type-expr) limit value)

    (business-error? value)
    (let [{:keys [type payload rollback?]} value]
      (when-not (and (keyword? type-expr) (contains? errors type))
        (throw (ex-info (str "Undeclared business error " type)
                        {:grafir/error :undeclared-business-error :type type})))
      [(assoc payload :__typename type) rollback?])

    (and success (vector? type-expr) (= :list (first type-expr))
         (sequential? value)
         (or (nil? limit) (<= (bounded-count (inc' limit) value) limit)))
    (reduce (fn [[items rollback?] item]
              (let [[resolved rollback-item?]
                    (resolve-value result (second type-expr) limit item)]
                [(conj items resolved) (or rollback? rollback-item?)]))
            [[] false]
            value)

    (and success (keyword? type-expr) (some? value))
    (let [tag (first (remove nil? [(when (map? value) (:__typename value))
                                   (when (map? value) (:grafir/type value))
                                   (:type (meta value))]))]
      (cond
        (some? tag)
        (do
          (when-not (or (= success (keyword tag)) (contains? errors (keyword tag)))
            (throw (ex-info (str "Undeclared result type " tag)
                            {:grafir/error :undeclared-result-type :type tag})))
          [value false])

        (map? value) [(assoc value :grafir/type success) false]
        :else [value false]))

    :else [value false]))


(defn resolve-result
  "Normalizes a field value and returns [value rollback?] for the executor."
  [field value]
  (resolve-value (::result field) (:type field) (:max field) value))


(defn read-value
  "Normalizes a read field value. Rollback applies only to root mutations."
  [field value]
  (if (or (::result field) (business-error? value))
    (first (resolve-result field value))
    value))


(defn- invalid!
  [context expression reason]
  (throw (ex-info (str "Invalid schema generic on " context ": " reason)
                  {:grafir/error :invalid-schema-generic
                   :context context
                   :expression expression})))


(defn- require-object!
  [kinds context expr type]
  (when-not (and (type-name? type) (= :object (get kinds type)))
    (invalid! context expr (str (pr-str type) " must name a declared object type"))))


(defn- register!
  [{:keys [reserved generated]} context type definition]
  (when (or (contains? reserved (name type))
            (when-let [existing (get @generated type)]
              (not= existing definition)))
    (throw (ex-info (str "Generated type " type " collides with another type on " context)
                    {:grafir/error :generic-type-collision
                     :type type
                     :context context})))
  (vswap! generated assoc type definition)
  type)


(defn- result-type!
  [{:keys [kinds] :as state} context [_ success errors :as expr] result-name]
  (when-not (and (= 3 (count expr)) (vector? errors) (seq errors))
    (invalid! context expr "expected [:result Success [Error ...]] with at least one error"))
  (doseq [member (cons success errors)]
    (require-object! kinds context expr member))
  (when-not (apply distinct? success errors)
    (invalid! context expr "result members must be distinct"))
  (let [errors (sort-by name errors)
        result-name (or result-name
                        (keyword (str (str/join "Or" (map name (cons success errors))) "Result")))]
    (register! state context result-name
               {:kind :union
                :members (into [success] errors)
                ::result {:success success :errors (set errors)}})))


(def ^:private page-info
  {:fields {:hasNextPage {:type [:non-null :Boolean]}
            :hasPreviousPage {:type [:non-null :Boolean]}
            :startCursor {:type :String}
            :endCursor {:type :String}}})


(defn- non-null-list
  [type]
  [:non-null [:list [:non-null type]]])


(defn- pagination-type!
  [{:keys [kinds] :as state} context [generic node :as expr]]
  (when-not (= 2 (count expr))
    (invalid! context expr (str "expected [" generic " Type]")))
  (require-object! kinds context expr node)
  (let [type-name (keyword (str (name node) (str/capitalize (name generic))))]
    (register!
      state context type-name
      (case generic
        :edge {:fields {:node {:type [:non-null node]}
                        :cursor {:type [:non-null :String]}}}
        :connection (let [edge (pagination-type! state context [:edge node])
                          info (register! state context :PageInfo page-info)]
                      {:fields {:edges {:type (non-null-list edge)}
                                :pageInfo {:type [:non-null info]}}})
        :page {:fields {:items {:type (non-null-list node)}
                        :totalCount {:type [:non-null :Int]}}}))))


(defn- expand-type!
  [state context expr]
  (if (vector? expr)
    (case (first expr)
      (:list :non-null) (if (= 2 (count expr))
                          [(first expr) (expand-type! state context (second expr))]
                          expr)
      :result (result-type! state context expr nil)
      (:connection :edge :page) (pagination-type! state context expr)
      expr)
    expr))


(defn- field-result-name
  [roots type field]
  (let [field-name (name field)
        suffix (str (Character/toUpperCase (.charAt ^String field-name 0)) (subs field-name 1) "Result")
        type-name (if (contains? roots type) suffix (str (name type) "_" suffix))]
    (keyword (if (str/starts-with? type-name "__") (str "Type" type-name) type-name))))


(defn- expand-field!
  [{:keys [kinds roots] :as state} type field definition]
  (let [context (str (name type) "." (name field))
        field-type (:type definition)]
    (cond
      (contains? definition :errors)
      (let [non-null? (and (vector? field-type) (= 2 (count field-type)) (= :non-null (first field-type)))
            success (if non-null? (second field-type) field-type)
            expr [:result success (:errors definition)]]
        (when-not (contains? #{:object :interface} (get kinds type))
          (invalid! context expr ":errors is only supported on output fields"))
        (when-not (type-name? field)
          (invalid! context expr ":errors requires a valid GraphQL field name"))
        (let [result (result-type! state context expr (field-result-name roots type field))]
          (-> definition
              (dissoc :errors)
              (assoc :type (if non-null? [:non-null result] result)))))

      (and (contains? #{:object :interface} (get kinds type)) (vector? field-type))
      (update definition :type #(expand-type! state context %))

      :else definition)))


(defn expand-types
  "Expands generic output fields into concrete GraphQL types before validation."
  [types kinds roots]
  (let [generated (volatile! {})
        state {:kinds kinds :roots roots :generated generated
               :reserved (into #{} (keep #(when (or (keyword? %) (string? %)) (name %))) (keys kinds))}
        expanded (reduce (fn [types [type definition]]
                           (reduce (fn [types [field field-def]]
                                     (assoc-in types [type :fields field]
                                               (expand-field! state type field field-def)))
                                   types
                                   (sort-by (comp pr-str key) (:fields definition))))
                         types
                         (sort-by (comp pr-str key) types))]
    (merge expanded @generated)))
