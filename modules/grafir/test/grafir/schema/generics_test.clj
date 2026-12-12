(ns grafir.schema.generics-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]))


(def ^:private domain-types
  {:User {:fields {:id {:type [:non-null :ID]}}}
   :Group {:fields {:name {:type :String}}}
   :Conflict {:fields {:message {:type [:non-null :String]}}}
   :Invalid {:fields {:message {:type :String}}}})


(defn- compile-fields
  [fields]
  (grafir/compile-schema {:types (assoc domain-types :Query {:fields fields})}))


(deftest expands-pagination-and-shares-concrete-types-test
  (let [edge {:node {:id "1"} :cursor "c1"}
        schema (compile-fields
                 {:users {:type [:connection :User]
                          :resolve (fn [_ _ _]
                                     {:edges [edge]
                                      :pageInfo {:hasNextPage false
                                                 :hasPreviousPage false
                                                 :startCursor "c1"
                                                 :endCursor "c1"}})}
                  :groups {:type [:connection :Group]}
                  :oneEdge {:type [:edge :User] :resolve (fn [_ _ _] edge)}
                  :page {:type [:non-null [:page :User]]
                         :resolve (fn [_ _ _] {:items [{:id "1"}] :totalCount 1})}})]
    (is (= #{:UserConnection :GroupConnection :UserEdge :GroupEdge :PageInfo :UserPage}
           (into #{} (remove (set (concat (keys domain-types) [:Query :Boolean :String :ID :Int :Float])))
                 (keys (:types schema)))))
    (is (= 100 (get-in schema [:types :UserConnection :fields :edges :max])))
    (is (= {:data {:users {:__typename "UserConnection"
                           :edges [{:__typename "UserEdge" :node {:id "1"} :cursor "c1"}]
                           :pageInfo {:__typename "PageInfo" :hasNextPage false :endCursor "c1"}}
                   :oneEdge {:__typename "UserEdge"}
                   :page {:__typename "UserPage" :items [{:id "1"}] :totalCount 1}}}
           (grafir/execute schema "{ users { __typename edges { __typename node { id } cursor }
                                             pageInfo { __typename hasNextPage endCursor } }
                                     oneEdge { __typename } page { __typename items { id } totalCount } }")))
    (is (re-find #"edges: \[UserEdge!\]!" (grafir/print-sdl schema)))))


(deftest executes-generic-unions-and-introspects-possible-types-test
  (let [schema (compile-fields
                 {:results {:type [:non-null [:list [:non-null [:result :User [:Invalid :Conflict]]]]]
                            :resolve (fn [_ _ _]
                                       [{:id "1"} (grafir/business-error :Conflict {:message "Duplicate"})])}
                  :other {:type [:result :User [:Conflict :Invalid]]
                          :resolve (fn [_ _ _] {:__typename "Invalid" :message "Invalid"})}
                  :batch {:type [:result :User [:Invalid :Conflict]]
                          :batch-resolve (fn [_ _ parents]
                                           (mapv (constantly {:id "2"}) parents))}})
        type-name :UserOrConflictOrInvalidResult]
    (is (= type-name (get-in schema [:types :Query :fields :other :type])))
    (is (= type-name (get-in schema [:types :Query :fields :batch :type])))
    (is (= [:User :Conflict :Invalid] (get-in schema [:types type-name :members])))
    (is (= {:data {:results [{:__typename "User" :id "1"}
                             {:__typename "Conflict" :message "Duplicate"}]
                   :other {:__typename "Invalid" :message "Invalid"}
                   :batch {:__typename "User" :id "2"}
                   :__type {:kind "UNION" :possibleTypes [{:name "Conflict"} {:name "Invalid"} {:name "User"}]}}}
           (grafir/execute schema "{ results { __typename ... on User { id } ... on Conflict { message } }
                                     other { __typename ... on Invalid { message } }
                                     batch { __typename ... on User { id } }
                                     __type(name: \"UserOrConflictOrInvalidResult\") { kind possibleTypes { name } } }")))
    (is (re-find #"union UserOrConflictOrInvalidResult = " (grafir/print-sdl schema)))))


(deftest validates-generic-expressions-and-name-collisions-test
  (testing "shorthand on an underscore-named parent generates a valid type name"
    (let [definition {:types (assoc domain-types :_ {:fields {:invite {:type :User :errors [:Conflict]}}})}
          schema (grafir/compile-schema definition)]
      (is (= :Type__InviteResult (get-in schema [:types :_ :fields :invite :type])))))
  (doseq [[field error] [[{:type [:page :Missing]} :invalid-schema-generic]
                         [{:type [:connection :String]} :invalid-schema-generic]
                         [{:type [:edge :User :Group]} :invalid-schema-generic]
                         [{:type [:result :User []]} :invalid-schema-generic]
                         [{:type [:result :User [:User]]} :invalid-schema-generic]
                         [{:type [:result :User [:Conflict :Conflict]]} :invalid-schema-generic]
                         [{:type [:result :User [:Invalid :String]]} :invalid-schema-generic]
                         [{:type [:result :User '(:Conflict)]} :invalid-schema-generic]
                         [{:type [:result :User [:Conflict] :Extra]} :invalid-schema-generic]
                         [{:type [:result :User [:Conflict]] :errors [:Invalid]} :invalid-schema-generic]
                         [{:type [:list :User] :errors [:Conflict]} :invalid-schema-generic]
                         [{:type :User :errors nil} :invalid-schema-generic]]]
    (let [failure (try (compile-fields {:invalid field}) (catch clojure.lang.ExceptionInfo e e))]
      (is (= error (:grafir/error (ex-data failure))) (pr-str field))))
  (testing "explicit types cannot be replaced by generated objects or unions"
    (doseq [[name field] [[:UserEdge {:type [:connection :User]}]
                          [:PageInfo {:type [:connection :User]}]
                          [:UserPage {:type [:page :User]}]
                          [:SaveResult {:type :User :errors [:Conflict]}]]]
      (let [definition {:types (assoc domain-types
                                      :Query {:fields {:save field}}
                                      name {:fields {:id {:type :ID}}})}
            failure (try (grafir/compile-schema definition) (catch clojure.lang.ExceptionInfo e e))]
        (is (= :generic-type-collision (:grafir/error (ex-data failure))))
        (is (= name (:type (ex-data failure)))))))
  (testing "different result signatures that generate the same name fail"
    (let [definition {:types (merge domain-types
                                    {:UserOrConflict (:User domain-types)
                                     :ConflictOrInvalid (:Conflict domain-types)
                                     :Query {:fields {:first {:type [:result :UserOrConflict [:Invalid]]}
                                                      :second {:type [:result :User [:ConflictOrInvalid]]}}}})}
          failure (try (grafir/compile-schema definition) (catch clojure.lang.ExceptionInfo e e))]
      (is (= :generic-type-collision (:grafir/error (ex-data failure)))))))


(deftest rejects-undeclared-business-errors-test
  (let [undeclared (fn [_ _ _] (grafir/business-error :Invalid {:message "Private"}))
        schema (compile-fields {:declared {:type :User :errors [:Conflict] :resolve undeclared}
                                :ordinary {:type :User :resolve undeclared}
                                :ordinaryList {:type [:list :User]
                                               :resolve (fn [ctx args parent]
                                                          [(undeclared ctx args parent)])}
                                :tagged {:type :User :errors [:Conflict]
                                         :resolve (fn [_ _ _] {:__typename "Invalid" :message "Private"})}})
        result (grafir/execute schema "{ declared { __typename } ordinary { id }
                                        ordinaryList { id } tagged { __typename } }")]
    (is (= {:declared nil :ordinary nil :ordinaryList [nil] :tagged nil} (:data result)))
    (is (= #{["declared"] ["ordinary"] ["ordinaryList" 0] ["tagged"]} (set (map :path (:errors result)))))
    (is (= #{"Internal server error"} (set (map :message (:errors result)))))
    (is (= #{{:code "INTERNAL_SERVER_ERROR"}} (set (map :extensions (:errors result)))))))


(deftest mutation-business-errors-control-rollback-test
  (let [events (atom [])
        schema (grafir/compile-schema
                 {:types (assoc domain-types
                                :Mutation {:fields {:createUser {:type [:non-null :User]
                                                                 :errors [:Conflict]
                                                                 :auth :allow
                                                                 :args {:rollback {:type :Boolean}}
                                                                 :resolve (fn [_ {:keys [rollback]} _]
                                                                            (grafir/business-error
                                                                              :Conflict {:message "Duplicate"}
                                                                              {:rollback? (true? rollback)}))}}})})
        wrap (fn [_ _ thunk]
               (try
                 (let [value (thunk)]
                   (swap! events conj :commit)
                   value)
                 (catch Exception e
                   (swap! events conj (:grafir/mutation-rollback (ex-data e)))
                   (throw e))))
        expected {:__typename "Conflict" :message "Duplicate"}]
    (is (= [:non-null :CreateUserResult] (get-in schema [:types :Mutation :fields :createUser :type])))
    (is (= {:data {:first expected :second expected}}
           (grafir/execute schema "mutation {
                                     first: createUser(rollback: true) { __typename ... on Conflict { message } }
                                     second: createUser { __typename ... on Conflict { message } }
                                   }" {:wrap-mutation wrap})))
    (is (= [true :commit] @events))
    (is (= {:data {:createUser expected}}
           (grafir/execute schema "mutation {
                                     createUser(rollback: true) { __typename ... on Conflict { message } }
                                   }")))))
