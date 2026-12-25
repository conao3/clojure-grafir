(ns grafir.abstract-plan-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter :as adapter]
    [grafir.core :as grafir]))


(def ^:private calls (atom []))


(def ^:private nodes
  [{:__typename :User :id "1" :ownerId "u1" :secret "s1"}
   {:__typename :Doc :id "2" :secret "s2"}
   {:__typename :User :id "3" :ownerId "u2" :secret "s3"}])


(def ^:private schema
  (grafir/compile-schema
    {:types {:Node {:kind :interface
                    :fields {:id {:type [:non-null :ID]}
                             :label {:type :String}
                             :secret {:type :String}}}
             :User {:interfaces [:Node]
                    :fields {:id {:type [:non-null :ID]}
                             :ownerId {:type :ID :internal? true}
                             :label {:type :String
                                     :resolve (fn [_ _ parent]
                                                (swap! calls conj [:user-label (:id parent)])
                                                (str "user-" (:id parent)))}
                             :secret {:type :String
                                      :auth [:self :ownerId]
                                      :requires [:ownerId]
                                      :on-deny :mask}}}
             :Doc {:interfaces [:Node]
                   :fields {:id {:type [:non-null :ID]}
                            :label {:type :String
                                    :batch-resolve (fn [_ _ parents]
                                                     (swap! calls conj [:doc-label (count parents)])
                                                     (mapv #(str "doc-" (:id %)) parents))}
                            :secret {:type :String
                                     :auth [:role :admin]
                                     :deny-code "DOC_SECRET"}}}
             :Query {:fields {:nodes {:type [:list :Node]
                                      :resolve (fn [_ _ _] nodes)}
                              :user {:type :User
                                     :resolve (fn [_ _ _] (first nodes))}}}}}))


(defn- node-fields
  [plan]
  (get-in plan [:plan/shape :fields 0 :children]))


(deftest interface-selection-plans-each-object-type-test
  (let [plan (grafir/explain schema "{ nodes { id label secret } }" {:ctx {:user-id "u1"}})
        fields (node-fields plan)
        by-key (group-by :response-key fields)]
    (testing "a field that plans identically on every object type stays shared"
      (is (= [{:parent-type :Node :type-conditions nil}]
             (mapv #(select-keys (merge {:type-conditions nil} %) [:parent-type :type-conditions])
                   (:id by-key)))))
    (testing "object-specific resolvers become one conditional step per object type"
      (is (= [[:Doc [:Doc]] [:User [:User]]]
             (mapv (juxt :parent-type :type-conditions) (:label by-key))))
      (is (= #{[:Doc :batch-resolve] [:User :resolve]}
             (into #{}
                   (comp (filter #(= :label (:step/field %)))
                         (map (juxt :step/parent-type :step/kind)))
                   (:plan/steps plan)))))
    (testing "object-specific :auth is decided per object type"
      (is (= [[:Doc :deny] [:User :allow]]
             (mapv (juxt :parent-type :static-auth) (:secret by-key))))
      (is (= #{{:type :Doc :field :secret :static :deny :on-deny :error}
               {:type :User :field :secret :static :dynamic :on-deny :mask}}
             (into #{} (map #(select-keys % [:type :field :static :on-deny]))
                   (get-in plan [:plan/auth :predicates])))))
    (testing "object-specific :requires are injected as conditioned internal fields"
      (is (= [{:parent-type :User :type-conditions [:User] :internal? true}]
             (mapv #(select-keys % [:parent-type :type-conditions :internal?])
                   (:ownerId by-key)))))))


(deftest interface-selection-executes-each-object-type-test
  (reset! calls [])
  (let [result (grafir/execute schema "{ nodes { id label secret } }" {:ctx {:user-id "u1"}})]
    (is (= [{:id "1" :label "user-1" :secret "s1"}
            {:id "2" :label "doc-2" :secret nil}
            {:id "3" :label "user-3" :secret nil}]
           (get-in result [:data :nodes])))
    (is (= [{:message "Not authorized"
             :path ["nodes" 1 "secret"]
             :extensions {:code "DOC_SECRET"}}]
           (:errors result))
        "the Doc denial errors with its own :deny-code, the User mask stays silent")
    (is (= #{[:user-label "1"] [:user-label "3"] [:doc-label 1]} (set @calls)))
    (is (= 3 (count @calls)))))


(deftest fragments-on-one-object-type-merge-test
  (let [plan (grafir/explain schema
                             "{ nodes { ... on Node { label } ... on User { label } } }"
                             {:ctx {:user-id "u1"}})
        labels (filter #(= :label (:response-key %)) (node-fields plan))]
    (is (= [[:Doc [:Doc]] [:User [:User]]]
           (mapv (juxt :parent-type :type-conditions) labels)))
    (is (= 2 (count (filter #(= :label (:step/field %)) (:plan/steps plan)))))))


(deftest interface-fragment-on-object-parent-uses-object-field-test
  (reset! calls [])
  (let [query "{ user { ... on Node { label secret } } }"
        plan (grafir/explain schema query {:ctx {:user-id "u2"}})
        fields (get-in plan [:plan/shape :fields 0 :children])]
    (is (= [:User :User] (mapv :parent-type (remove :internal? fields))))
    (is (= [:resolve :resolve] (mapv :step/kind (:plan/steps plan))))
    (is (= {:data {:user {:label "user-1" :secret nil}}}
           (grafir/execute schema query {:ctx {:user-id "u2"}})))
    (is (= [[:user-label "1"]] @calls))))


(deftest cost-bound-covers-every-object-type-test
  (let [shared (grafir/explain schema "{ nodes { id } }")
        specialized (grafir/explain schema "{ nodes { label } }")]
    (is (< (:plan/cost-bound shared) (:plan/cost-bound specialized))
        "one cost node per object type alternative keeps the bound sound")))


;; ---------------------------------------------------------------------------
;; Object-specific :requires
;; ---------------------------------------------------------------------------

(def ^:private owned-schema
  (let [owned-fields {:ownerId {:type :ID}
                      :secret {:type :String}}
        protected-fields (assoc owned-fields
                                :secret {:type :String
                                         :auth [:self :ownerId]
                                         :requires [:ownerId]
                                         :on-deny :mask})]
    (grafir/compile-schema
      {:types {:Owned {:kind :interface :fields owned-fields}
               :Plain {:interfaces [:Owned] :fields owned-fields}
               :Guarded {:interfaces [:Owned] :fields protected-fields}
               :Vault {:interfaces [:Owned] :fields protected-fields}
               :Query {:fields {:items {:type [:list :Owned]
                                        :resolve (fn [_ _ _]
                                                   [{:__typename :Plain :ownerId "p" :secret "s1"}
                                                    {:__typename :Guarded :ownerId "u1" :secret "s2"}
                                                    {:__typename :Vault :ownerId "u2" :secret "s3"}])}}}}})))


(defn- injected-requires
  [query]
  (into []
        (comp (filter :internal?)
              (map (juxt :parent-type :field-name :type-conditions)))
        (node-fields (grafir/explain owned-schema query {:ctx {:user-id "u1"}}))))


(deftest object-specific-requires-injection-test
  (testing "a field selected on another object type does not satisfy :requires"
    (is (= [[:Guarded :ownerId [:Guarded]]]
           (injected-requires "{ items { ... on Plain { ownerId } ... on Guarded { secret } } }")))
    (is (= [[:Vault :ownerId [:Vault]]]
           (injected-requires "{ items { ... on Guarded { ownerId secret } ... on Vault { secret } } }"))))
  (testing "a field selected on the same object type satisfies :requires"
    (is (= [] (injected-requires "{ items { ... on Guarded { ownerId secret } } }")))
    (is (= [] (injected-requires "{ items { ... on Guarded { secret } ... on Guarded { owner: ownerId } } }"))))
  (testing "a field selected on every object type satisfies :requires"
    (is (= [] (injected-requires "{ items { ownerId ... on Guarded { secret } } }")))
    (is (= [] (injected-requires "{ items { ... on Owned { ownerId secret } } }"))))
  (testing "each object type that lacks the field gets its own injection"
    (is (= [[:Guarded :ownerId [:Guarded]] [:Vault :ownerId [:Vault]]]
           (injected-requires "{ items { ... on Plain { ownerId } secret } }"))))
  (testing "the injected field stays out of the response"
    (is (= {:data {:items [{:ownerId "p"} {:secret "s2"} {:secret nil}]}}
           (grafir/execute owned-schema
                           "{ items { ... on Plain { ownerId } ... on Guarded { secret } ... on Vault { secret } } }"
                           {:ctx {:user-id "u1"}})))))


;; ---------------------------------------------------------------------------
;; Object-specific adapter steps
;; ---------------------------------------------------------------------------

(defrecord RecordingAdapter
  [log]

  adapter/DataSourceAdapter

  (compile-type [_ _ _ _] {})


  (compile-field [_ _ _ _ _] {})


  (validate-plan-field [_ _ _ _] :ok)


  (plan-step
    [_ step-ctx]
    {:step/id (:step/id step-ctx)
     :step/level (:step/level step-ctx)
     :step/depends-on (:step/depends-on step-ctx)
     :step/kind :mem/select
     :mem/parent-type (:parent-type step-ctx)})


  (execute-step
    [_ _ step parent-rows]
    (swap! log conj [(:mem/parent-type step) (mapv :id parent-rows)])
    (into {} (map (fn [row] [(:id row) {:id (str "owner-of-" (:id row))}])) parent-rows)))


(deftest object-specific-adapter-step-test
  (let [log (atom [])
        schema (grafir/compile-schema
                 {:adapters {:mem (->RecordingAdapter log)}
                  :types {:Owner {:fields {:id {:type [:non-null :ID]}}}
                          :Asset {:kind :interface
                                  :fields {:id {:type [:non-null :ID]}
                                           :owner {:type :Owner}}}
                          :Stored {:interfaces [:Asset]
                                   :adapter :mem
                                   :fields {:id {:type [:non-null :ID]}
                                            :owner {:type :Owner :adapter :mem}}}
                          :Inline {:interfaces [:Asset]
                                   :fields {:id {:type [:non-null :ID]}
                                            :owner {:type :Owner}}}
                          :Query {:fields {:assets {:type [:list :Asset]
                                                    :resolve (fn [_ _ _]
                                                               [{:__typename :Stored :id "a"}
                                                                {:__typename :Inline :id "b"
                                                                 :owner {:id "inline-owner"}}
                                                                {:__typename :Stored :id "c"}])}}}}})
        query "{ assets { owner { id } } }"
        plan (grafir/explain schema query)]
    (is (= [[:Stored :mem/select true]]
           (into []
                 (comp (filter :step/adapter)
                       (map (juxt :step/parent-type :step/kind :step/batch?)))
                 (:plan/steps plan))))
    (is (= {:data {:assets [{:owner {:id "owner-of-a"}}
                            {:owner {:id "inline-owner"}}
                            {:owner {:id "owner-of-c"}}]}}
           (grafir/execute schema query)))
    (is (= [[:Stored ["a" "c"]]] @log))))
