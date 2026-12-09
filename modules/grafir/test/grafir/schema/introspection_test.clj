(ns grafir.schema.introspection-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.schema.core :as schema]
    [grafir.schema.introspection :as intro]))


(defn- sample-schema
  [extra-opts]
  (schema/compile-schema
    (merge
      {:description "Test GraphQL API"
       :malli/registry {:domain/user [:map
                                      [:id :gql/id]
                                      [:email :string]
                                      [:password-hash :string]]}
       :types {:Node {:kind :interface
                      :fields {:id {:type [:non-null :ID]}}}
               :Status {:kind :enum
                        :values [:ACTIVE {:name :ARCHIVED :deprecation-reason "Old status"}]}
               :User {:malli/ref :domain/user
                      :expose [:id :email]
                      :interfaces [:Node]}
               :Lookup {:kind :input-object
                        :one-of? true
                        :fields {:id {:type :ID}
                                 :email {:type :String}}}
               :Filter {:kind :input-object
                        :fields {:status {:type :Status :default :ACTIVE}}}
               :Query {:fields {:user {:type :User
                                       :args {:lookup {:type :Lookup}}}
                                :oldField {:type :String
                                           :deprecation-reason "Use user"}}}}}
      extra-opts)))


(deftest introspection-schema-and-type-test
  (testing "builds __schema, __type, and __typename reflecting compiled schema and excluding unexposed fields"
    (let [s (sample-schema {})
          res (intro/introspect-schema s {})
          type-names (set (map :name (:types res)))]
      (is (= "Test GraphQL API" (:description res)))
      (is (= {:kind "OBJECT" :name "Query" :ofType nil} (:queryType res)))
      (is (nil? (:mutationType res)))
      (is (nil? (:subscriptionType res)))
      ;; Includes user types, built-in scalars, and introspection meta-types
      (doseq [expected ["Query" "User" "Node" "Status" "Lookup" "Filter"
                        "String" "ID" "__Schema" "__Type" "__Field"
                        "__InputValue" "__EnumValue" "__Directive"
                        "__TypeKind" "__DirectiveLocation"]]
        (is (contains? type-names expected) (str "Missing type: " expected)))
      ;; Unexposed Malli field :password-hash is absent from __type(name: "User")
      (let [user-type (intro/introspect-type s {} "User")
            user-field-names (set (map :name (:fields user-type)))]
        (is (= "OBJECT" (:kind user-type)))
        (is (= #{"id" "email"} user-field-names))
        (is (nil? (:isOneOf user-type))))
      ;; isOneOf on __Type per GraphQL September 2025/2026
      (let [lookup-type (intro/introspect-type s {} "Lookup")
            filter-type (intro/introspect-type s {} "Filter")]
        (is (= "INPUT_OBJECT" (:kind lookup-type)))
        (is (true? (:isOneOf lookup-type)))
        (is (false? (:isOneOf filter-type)))
        (is (= "ACTIVE" (:defaultValue (first (:inputFields filter-type))))))
      ;; Interface possibleTypes
      (let [node-type (intro/introspect-type s {} "Node")]
        (is (= [{:kind "OBJECT" :name "User" :ofType nil}]
               (:possibleTypes node-type))))
      ;; Deprecated fields & enum values filtered by default, included with option
      (let [query-default (intro/introspect-type s {} "Query")
            query-all (intro/introspect-type s {} "Query" {:include-deprecated? true})
            status-default (intro/introspect-type s {} "Status")
            status-all (intro/introspect-type s {} "Status" {:include-deprecated? true})]
        (is (= ["user"] (mapv :name (:fields query-default))))
        (is (= ["oldField" "user"] (mapv :name (:fields query-all))))
        (is (= ["ACTIVE"] (mapv :name (:enumValues status-default))))
        (is (= ["ACTIVE" "ARCHIVED"] (mapv :name (:enumValues status-all)))))
      ;; __typename
      (is (= "User" (intro/introspect-typename :User))))))


(deftest introspection-access-control-test
  (testing "rejects introspection when :introspection? is false"
    (let [s (sample-schema {:introspection? false})]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"introspection is disabled"
            (intro/introspect-schema s {})))
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"introspection is disabled"
            (intro/introspect-type s {} "User")))))

  (testing "enforces :introspection-auth rule"
    (let [s (sample-schema {:introspection-auth [:role :admin]})]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"Unauthorized GraphQL introspection"
            (intro/introspect-schema s {:roles #{:user}})))
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"Unauthorized GraphQL introspection"
            (intro/introspect-type s {:roles #{:user}} "User")))
      (is (some? (intro/introspect-schema s {:roles #{:admin}})))
      (is (some? (intro/introspect-type s {:roles #{:admin}} "User"))))))
