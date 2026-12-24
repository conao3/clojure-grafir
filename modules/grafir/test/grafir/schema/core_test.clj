(ns grafir.schema.core-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter :as adapter]
    [grafir.schema.core :as schema]))


(defn- dummy-scalar
  []
  {:parse-literal str
   :parse-value str
   :serialize str})


(deftest compile-basic-schema-test
  (testing "compiles objects, interfaces, unions, enums, input-objects, scalars, directives and preserves fns"
    (let [user-resolver (fn [_ctx args _parent] {:id (:id args)})
          batch-fn (fn [_ctx _args parents] parents)
          compiled
          (schema/compile-schema
            {:description "Demo API"
             :scalars {:DateTime (assoc (dummy-scalar)
                                        :description "ISO-8601 timestamp"
                                        :specified-by-url "https://scalars.graphql.org/andimarek/date-time")}
             :directives {:cacheControl {:locations [:FIELD_DEFINITION :OBJECT]
                                         :args {:maxAge {:type :Int :default 60}}}}
             :policies {:admin-or-self [:or [:role :admin] [:self :id]]}
             :types {:Node {:kind :interface
                            :fields {:id {:type [:non-null :ID]}}}
                     :Role {:kind :enum
                            :values [:ADMIN :USER {:name :LEGACY :deprecation-reason "Use USER"}]}
                     :SearchResult {:kind :union
                                    :members [:User :Post]}
                     :UserFilter {:kind :input-object
                                  :fields {:role {:type :Role}
                                           :and {:type [:list [:non-null :UserFilter]]}}}
                     :LookupInput {:kind :input-object
                                   :one-of? true
                                   :fields {:id {:type :ID}
                                            :email {:type :String}}}
                     :User {:interfaces [:Node]
                            :fields {:id {:type [:non-null :ID]}
                                     :email {:type :String
                                             :auth :admin-or-self
                                             :on-deny :mask}
                                     :posts {:type [:list [:non-null :Post]]
                                             :args {:limit {:type :Int :max 25}}
                                             :batch-resolve batch-fn}}}
                     :Post {:interfaces [:Node]
                            :fields {:id {:type [:non-null :ID]}
                                     :createdAt {:type :DateTime}}}
                     :Query {:fields {:user {:type :User
                                             :args {:id {:type [:non-null :ID]}}
                                             :resolve user-resolver}
                                      :users {:type [:non-null [:list [:non-null :User]]]}}}
                     :Mutation {:fields {:deleteUser {:type :Boolean
                                                      :args {:id {:type [:non-null :ID]}}
                                                      :auth [:role :admin]
                                                      :resolve (fn [_ _ _] true)}}}}})]
      (is (= 1 (:schema/version compiled)))
      (is (= :Query (:query-type compiled)))
      (is (= :Mutation (:mutation-type compiled)))
      (is (identical? user-resolver (:resolve (schema/get-field compiled :Query :user))))
      (is (identical? batch-fn (:batch-resolve (schema/get-field compiled :User :posts))))
      ;; Automatic :requires from :auth policy
      (is (= #{:id} (:requires (schema/get-field compiled :User :email))))
      ;; List :max resolution (from arg :max and from schema :default-list-max)
      (is (= 25 (:max (schema/get-field compiled :User :posts))))
      (is (= 100 (:max (schema/get-field compiled :Query :users))))
      ;; Built-in scalars and directives present
      (is (contains? (:types compiled) :String))
      (is (contains? (:directives compiled) :oneOf))
      (is (contains? (:directives compiled) :cacheControl)))))


(deftest fail-closed-and-mask-validation-test
  (testing "rejects Mutation fields without :auth in default fail-closed mode"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"requires explicit :auth"
          (schema/compile-schema
            {:types {:Query {:fields {:ok {:type :Boolean}}}
                     :Mutation {:fields {:doSomething {:type :Boolean}}}}}))))

  (testing "accepts Mutation fields with explicit :auth :allow"
    (let [s (schema/compile-schema
              {:types {:Query {:fields {:ok {:type :Boolean}}}
                       :Mutation {:fields {:login {:type :Boolean :auth :allow
                                                   :resolve (constantly true)}}}}})]
      (is (= :allow (:auth (schema/get-field s :Mutation :login))))))

  (testing "rejects :protected? true object fields without :auth"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"requires explicit :auth"
          (schema/compile-schema
            {:types {:Secret {:protected? true
                              :fields {:token {:type :String}}}
                     :Query {:fields {:secret {:type :Secret}}}}}))))

  (testing "allows :protected? true object fields when :auth :allow is explicit"
    (let [s (schema/compile-schema
              {:types {:Secret {:protected? true
                                :fields {:token {:type :String :auth :allow}}}
                       :Query {:fields {:secret {:type :Secret}}}}})]
      (is (= :allow (:auth (schema/get-field s :Secret :token))))))

  (testing "rejects :on-deny :mask on Non-Null fields at compile time"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Cannot use :on-deny :mask on Non-Null"
          (schema/compile-schema
            {:types {:User {:fields {:email {:type [:non-null :String]
                                             :auth [:role :admin]
                                             :on-deny :mask}}}
                     :Query {:fields {:user {:type :User}}}}})))))


(deftest type-and-interface-and-cycle-validations-test
  (testing "rejects unknown referenced types"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Unknown GraphQL type"
          (schema/compile-schema
            {:types {:Query {:fields {:x {:type :MissingType}}}}}))))

  (testing "rejects invalid interface implementations"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"missing field"
          (schema/compile-schema
            {:types {:Node {:kind :interface :fields {:id {:type [:non-null :ID]}}}
                     :User {:interfaces [:Node] :fields {:name {:type :String}}}
                     :Query {:fields {:u {:type :User}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"not a subtype"
          (schema/compile-schema
            {:types {:Node {:kind :interface :fields {:id {:type [:non-null :ID]}}}
                     :User {:interfaces [:Node] :fields {:id {:type :ID}}}
                     :Query {:fields {:u {:type :User}}}}}))))

  (testing "rejects non-object union members"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"must be an :object type"
          (schema/compile-schema
            {:types {:BadUnion {:kind :union :members [:String]}
                     :Query {:fields {:u {:type :BadUnion}}}}}))))

  (testing "rejects invalid enum value names"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Invalid GraphQL enum value name"
          (schema/compile-schema
            {:types {:BadEnum {:kind :enum :values [:true]}
                     :Query {:fields {:e {:type :BadEnum}}}}}))))

  (testing "rejects invalid @oneOf input objects"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"must be nullable"
          (schema/compile-schema
            {:types {:BadOneOf {:kind :input-object
                                :one-of? true
                                :fields {:id {:type [:non-null :ID]}}}
                     :Query {:fields {:ok {:type :Boolean :args {:in {:type :BadOneOf}}}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"cannot have a default value"
          (schema/compile-schema
            {:types {:BadOneOf {:kind :input-object
                                :one-of? true
                                :fields {:id {:type :ID :default "1"}}}
                     :Query {:fields {:ok {:type :Boolean :args {:in {:type :BadOneOf}}}}}}}))))

  (testing "rejects cyclic non-null input objects, allows nullable/list recursive input objects"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"non-nullable cycle"
          (schema/compile-schema
            {:types {:A {:kind :input-object :fields {:b {:type [:non-null :B]}}}
                     :B {:kind :input-object :fields {:a {:type [:non-null :A]}}}
                     :Query {:fields {:ok {:type :Boolean :args {:a {:type :A}}}}}}})))
    (let [s (schema/compile-schema
              {:types {:NodeIn {:kind :input-object
                                :fields {:next {:type :NodeIn}
                                         :children {:type [:non-null [:list [:non-null :NodeIn]]]}}}
                       :Query {:fields {:ok {:type :Boolean :args {:n {:type :NodeIn}}}}}}})]
      (is (some? (schema/get-type s :NodeIn)))))

  (testing "rejects invalid list :max"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Invalid :max"
          (schema/compile-schema
            {:types {:Query {:fields {:items {:type [:list :String] :max 0}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Invalid :default-list-max"
          (schema/compile-schema
            {:default-list-max -5
             :types {:Query {:fields {:items {:type [:list :String]}}}}})))))


(deftest adapter-hooks-test
  (testing "invokes registered DataSourceAdapter compile-type and compile-field hooks"
    (let [calls (atom [])
          test-adapter (reify adapter/DataSourceAdapter
                         (compile-type
                           [_ type-name type-def _schema-opts]
                           (swap! calls conj [:compile-type type-name (:table type-def)])
                           {:compiled-table (:table type-def)})

                         (compile-field
                           [_ type-name field-name field-def _schema-opts]
                           (swap! calls conj [:compile-field type-name field-name (:column field-def)])
                           {:compiled-column (or (:column field-def) (name field-name))})

                         (validate-plan-field [_ _ _ _] true)

                         (plan-step [_ step-ctx] step-ctx)

                         (execute-step [_ _ _ _] []))
          compiled (schema/compile-schema
                     {:adapters {:mem test-adapter}
                      :types {:User {:adapter :mem
                                     :table "users"
                                     :fields {:id {:type [:non-null :ID] :column "user_id"}
                                              :name {:type :String}}}
                              :Query {:fields {:user {:type :User}}}}})]
      (is (= {:compiled-table "users"}
             (:adapter-meta (schema/get-type compiled :User))))
      (is (= {:compiled-column "user_id"}
             (:adapter-meta (schema/get-field compiled :User :id))))
      (is (= {:compiled-column "name"}
             (:adapter-meta (schema/get-field compiled :User :name))))
      (is (= 3 (count @calls))))))


(deftest interface-cycles-and-transitivity-test
  (testing "rejects 2-step and 3-step interface inheritance cycles"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"cycle"
          (schema/compile-schema
            {:auth-mode :permissive
             :types {:A {:kind :interface :interfaces [:B] :fields {:id {:type :ID}}}
                     :B {:kind :interface :interfaces [:A] :fields {:id {:type :ID}}}
                     :Query {:fields {:a {:type :A}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"cycle"
          (schema/compile-schema
            {:auth-mode :permissive
             :types {:A {:kind :interface :interfaces [:B] :fields {:id {:type :ID}}}
                     :B {:kind :interface :interfaces [:C] :fields {:id {:type :ID}}}
                     :C {:kind :interface :interfaces [:A] :fields {:id {:type :ID}}}
                     :Query {:fields {:a {:type :A}}}}}))))

  (testing "enforces transitive interface declarations on implementing objects and interfaces"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"transitively"
          (schema/compile-schema
            {:auth-mode :permissive
             :types {:Node {:kind :interface :fields {:id {:type [:non-null :ID]}}}
                     :NamedNode {:kind :interface
                                 :interfaces [:Node]
                                 :fields {:id {:type [:non-null :ID]}
                                          :name {:type [:non-null :String]}}}
                     :Item {:kind :object
                            :interfaces [:NamedNode]
                            :fields {:id {:type [:non-null :ID]}
                                     :name {:type [:non-null :String]}}}
                     :Query {:fields {:item {:type :Item}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"transitively"
          (schema/compile-schema
            {:auth-mode :permissive
             :types {:Node {:kind :interface :fields {:id {:type [:non-null :ID]}}}
                     :NamedNode {:kind :interface
                                 :interfaces [:Node]
                                 :fields {:id {:type [:non-null :ID]}
                                          :name {:type [:non-null :String]}}}
                     :SubInterface {:kind :interface
                                    :interfaces [:NamedNode]
                                    :fields {:id {:type [:non-null :ID]}
                                             :name {:type [:non-null :String]}
                                             :tag {:type :String}}}
                     :Query {:fields {:s {:type :SubInterface}}}}})))
    (let [ok (schema/compile-schema
               {:auth-mode :permissive
                :types {:Node {:kind :interface :fields {:id {:type [:non-null :ID]}}}
                        :NamedNode {:kind :interface
                                    :interfaces [:Node]
                                    :fields {:id {:type [:non-null :ID]}
                                             :name {:type [:non-null :String]}}}
                        :Item {:kind :object
                               :interfaces [:Node :NamedNode]
                               :fields {:id {:type [:non-null :ID]}
                                        :name {:type [:non-null :String]}}}
                        :Query {:fields {:item {:type :Item}}}}})]
      (is (= [:Node :NamedNode] (:interfaces (schema/get-type ok :Item)))))))
