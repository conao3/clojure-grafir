(ns grafir.adapter-metadata-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter :as adapter]
    [grafir.core :as grafir]
    [grafir.schema.core :as schema]))


(defn- recording-adapter
  "A DataSourceAdapter that records compile-type calls and returns the
   type-level keys in namespace ns-name as adapter metadata."
  [ns-name calls]
  (reify adapter/DataSourceAdapter
    (compile-type
      [_ type-name type-def _]
      (swap! calls conj type-name)
      (into {} (filter (fn [[k _]] (and (keyword? k) (= ns-name (namespace k))))) type-def))

    (compile-field [_ _ _ _ _] nil)

    (validate-plan-field [_ _ _ _] :ok)

    (plan-step [_ step-ctx] step-ctx)

    (execute-step [_ _ _ _] nil)))


(deftest inferred-type-adapter-test
  (testing "a type carrying keys in a registered adapter namespace is compiled by that adapter"
    (let [calls (atom [])
          compiled (schema/compile-schema
                     {:auth-mode :permissive
                      :adapters {:mem (recording-adapter "mem" calls)}
                      :types {:Item {:kind :object
                                     :mem/table "items"
                                     :fields {:id {:type [:non-null :ID]}}}
                              :Query {:fields {:item {:type :Item :resolve (fn [_ _ _] nil)}}}}})
          item (schema/get-type compiled :Item)]
      (is (= [:Item] @calls))
      (is (= :mem (:adapter item)))
      (is (= {:mem/table "items"} (:adapter-meta item)))
      (testing "fields keep their own binding"
        (is (nil? (:adapter (schema/get-field compiled :Item :id)))))))

  (testing "a type targeted by fields bound to one adapter is compiled by that adapter"
    (let [calls (atom [])
          compiled (schema/compile-schema
                     {:auth-mode :permissive
                      :adapters {:mem (recording-adapter "mem" calls)}
                      :types {:Item {:kind :object
                                     :fields {:id {:type [:non-null :ID]}}}
                              :Query {:fields {:items {:type [:list [:non-null :Item]] :adapter :mem}}}}})]
      (is (= [:Item] @calls))
      (is (= :mem (:adapter (schema/get-type compiled :Item))))))

  (testing "an explicit :adapter wins over inference"
    (let [mem-calls (atom [])
          other-calls (atom [])
          compiled (schema/compile-schema
                     {:auth-mode :permissive
                      :adapters {:mem (recording-adapter "mem" mem-calls)
                                 :other (recording-adapter "other" other-calls)}
                      :types {:Item {:kind :object
                                     :adapter :other
                                     :mem/table "items"
                                     :other/table "things"
                                     :fields {:id {:type [:non-null :ID]}}}
                              :Query {:fields {:items {:type [:list :Item] :adapter :mem}}}}})]
      (is (empty? @mem-calls))
      (is (= [:Item] @other-calls))
      (is (= {:other/table "things"} (:adapter-meta (schema/get-type compiled :Item))))))

  (testing "a type targeted by fields of two adapters stays unbound"
    (let [mem-calls (atom [])
          other-calls (atom [])
          compiled (schema/compile-schema
                     {:auth-mode :permissive
                      :adapters {:mem (recording-adapter "mem" mem-calls)
                                 :other (recording-adapter "other" other-calls)}
                      :types {:Item {:kind :object
                                     :fields {:id {:type [:non-null :ID]}}}
                              :Query {:fields {:a {:type :Item :adapter :mem}
                                               :b {:type :Item :adapter :other}}}}})
          item (schema/get-type compiled :Item)]
      (is (empty? @mem-calls))
      (is (empty? @other-calls))
      (is (nil? (:adapter item)))
      (is (nil? (:adapter-meta item))))))


(deftest compile-field-all-types-test
  (let [validating (reify adapter/DataSourceAdapter
                     (compile-type [_ _ _ _] nil)

                     (compile-field
                       [_ type-name field-name field-def schema-opts]
                       (let [target (schema/unwrap-type (:type field-def))
                             target-def (get (:all-types schema-opts) target)]
                         (when (and (= :object (:kind target-def))
                                    (nil? (:mem/table target-def)))
                           (throw (ex-info (str "Missing :mem/table on " target " for "
                                                (name type-name) "." (name field-name))
                                           {:grafir/error :missing-table
                                            :type target})))
                         nil))

                     (validate-plan-field [_ _ _ _] :ok)

                     (plan-step [_ step-ctx] step-ctx)

                     (execute-step [_ _ _ _] nil))
        schema-def (fn [item-def]
                     {:auth-mode :permissive
                      :adapters {:mem validating}
                      :types {:Item item-def
                              :Query {:fields {:items {:type [:list :Item] :adapter :mem}}}}})]
    (testing "compile-field sees every raw type definition through :all-types"
      (is (some? (schema/compile-schema
                   (schema-def {:kind :object
                                :mem/table "items"
                                :fields {:id {:type [:non-null :ID]}}})))))
    (testing "an adapter rejects a missing target table at compile time"
      (let [ex (try
                 (schema/compile-schema (schema-def {:kind :object
                                                     :fields {:id {:type [:non-null :ID]}}}))
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (= :missing-table (:grafir/error (ex-data ex))))))))


;; ---------------------------------------------------------------------------
;; FieldValueAdapter: :parent-type-def and child batch parent keys
;; ---------------------------------------------------------------------------

(defn- read-attr
  "Reads a field from a :mem record by GraphQL name, then by :mem/attr at the
   top level, then by :mem/attr inside the type's :mem/doc-attr map."
  [{:keys [field-name field-def parent-type-def]} record]
  (let [attr (or (get-in field-def [:adapter-meta :mem/attr]) field-name)
        doc-attr (get-in parent-type-def [:adapter-meta :mem/doc-attr])]
    (cond
      (contains? record field-name) (get record field-name)
      (contains? record attr) (get record attr)
      (some? doc-attr) (get-in record [doc-attr attr]))))


(defn- mem-adapter
  [field-infos]
  (reify
    adapter/DataSourceAdapter

    (compile-type
      [_ _ type-def _]
      (select-keys type-def [:mem/doc-attr]))

    (compile-field
      [_ _ _ field-def _]
      (select-keys field-def [:mem/attr]))

    (validate-plan-field [_ _ _ _] :ok)

    (plan-step
      [_ step-ctx]
      (cond-> {:step/id (:step/id step-ctx)
               :step/level (:step/level step-ctx)
               :step/depends-on (:step/depends-on step-ctx)
               :step/kind (if (= :child (:kind step-ctx)) :mem/owners :mem/items)
               :step/adapter :mem}
        (= :child (:kind step-ctx))
        (assoc :step/batch? true
               :step/batch-parent-key (:parent-key-field step-ctx))))

    (execute-step
      [_ _ step parent-rows]
      (case (:step/kind step)
        :mem/items [{:id "i1" :name "Query item"}]
        :mem/owners (into {}
                          (map (fn [row]
                                 (let [k (or (:id row) (:pk row) (get-in row [:doc :id]))]
                                   [k {:name (str "Owner of " k)}])))
                          parent-rows)))


    adapter/FieldValueAdapter

    (read-field-value
      [_ field-info record]
      (swap! field-infos conj field-info)
      (read-attr field-info record))))


(defn- mem-schema
  [field-infos]
  (grafir/compile-schema
    {:auth-mode :permissive
     :adapters {:mem (mem-adapter field-infos)}
     :types {:Owner {:kind :object
                     :fields {:name {:type :String}}}
             :LooseItem {:kind :object
                         :mem/doc-attr :doc
                         :fields {:id {:type [:non-null :ID]}
                                  :owner {:type :Owner :adapter :mem}}}
             :Item {:kind :object
                    :adapter :mem
                    :mem/doc-attr :doc
                    :fields {:id {:type [:non-null :ID] :mem/attr :pk}
                             :name {:type :String :mem/attr :label}
                             :owner {:type :Owner}}}
             :Query {:fields {:items {:type [:list :Item] :adapter :mem}}}
             :Mutation {:fields {:createItem {:type :Item
                                              :adapter nil
                                              :resolve (fn [_ _ _]
                                                         {:pk "raw-1" :doc {:label "Raw item"}})}
                                 :createLooseItem {:type :LooseItem
                                                   :resolve (fn [_ _ _] {:doc {:id "raw-2"}})}}}}}))


(deftest field-value-adapter-parent-type-def-test
  (testing "read-field-value receives the compiled parent type definition"
    (let [field-infos (atom [])
          res (grafir/execute (mem-schema field-infos) "mutation { createItem { name } }" {})]
      (is (= {:data {:createItem {:name "Raw item"}}} res))
      (let [info (first (filter #(= :name (:field-name %)) @field-infos))]
        (is (= :Item (:parent-type info)))
        (is (= :Item (get-in info [:parent-type-def :name])))
        (is (= {:mem/doc-attr :doc} (get-in info [:parent-type-def :adapter-meta])))))))


(deftest batch-parent-key-through-field-value-adapter-test
  (testing "query rows keyed by the GraphQL field name"
    (let [res (grafir/execute (mem-schema (atom [])) "{ items { id owner { name } } }" {})]
      (is (= {:data {:items [{:id "i1" :owner {:name "Owner of i1"}}]}} res))))

  (testing "raw mutation rows keyed by an aliased attribute"
    (let [res (grafir/execute (mem-schema (atom [])) "mutation { createItem { id owner { name } } }" {})]
      (is (= {:data {:createItem {:id "raw-1" :owner {:name "Owner of raw-1"}}}} res))))

  (testing "the parent key is read only when the selection omits it"
    (let [res (grafir/execute (mem-schema (atom [])) "mutation { createItem { owner { name } } }" {})]
      (is (= {:data {:createItem {:owner {:name "Owner of raw-1"}}}} res))))

  (testing "an unbound parent key field is read through the parent type's inferred adapter"
    (let [res (grafir/execute (mem-schema (atom [])) "mutation { createLooseItem { owner { name } } }" {})]
      (is (= {:data {:createLooseItem {:owner {:name "Owner of raw-2"}}}} res)))))
