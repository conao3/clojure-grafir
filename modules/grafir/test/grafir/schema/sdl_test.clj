(ns grafir.schema.sdl-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter :as adapter]
    [grafir.gql.sdl-printer :as sdl-printer]
    [grafir.schema.core :as schema]
    [grafir.schema.sdl :as sdl]))


(defn- dummy-scalar
  []
  {:parse-literal str
   :parse-value str
   :serialize str})


(defn- dummy-adapter
  []
  (reify adapter/DataSourceAdapter
    (compile-type
      [_ type-name type-def _schema-opts]
      {:compiled-type type-name
       :table (:pg/table type-def)})

    (compile-field
      [_ type-name field-name field-def _schema-opts]
      {:compiled-field [type-name field-name]
       :column (:pg/column field-def)})

    (validate-plan-field
      [_ _field-ir _args _auth-meta]
      nil)

    (plan-step
      [_ step-ctx]
      step-ctx)

    (execute-step
      [_ _exec-ctx _step _parent-rows]
      [])))


(def ^:private rich-sdl
  "\"\"\"Demo API schema\"\"\"
   directive @meta on DIRECTIVE_DEFINITION | OBJECT | SCHEMA
   directive @tag(name: String = \"default\") repeatable @meta on FIELD_DEFINITION | OBJECT

   \"\"\"ISO-8601 timestamp\"\"\"
   scalar DateTime @specifiedBy(url: \"https://scalars.graphql.org/andimarek/date-time\")

   interface Node {
     id: ID!
   }

   interface Timestamped implements Node {
     id: ID!
     createdAt: DateTime!
   }

   enum Status {
     ACTIVE
     INACTIVE @deprecated(reason: \"Use ARCHIVED\")
     ARCHIVED
   }

   input UserLookup @oneOf {
     id: ID
     email: String
   }

   input UserFilter {
     status: Status = ACTIVE
     tags: [String!] = [\"a\", \"b\"]
     limit: Int = 10
     note: String = null
   }

   type User implements Node & Timestamped @tag(name: \"core\") {
     id: ID!
     createdAt: DateTime!
     fullName: String!
     email: String
     aiSummary: String
     status: Status!
     posts(limit: Int = 10): [Post!]!
     legacyField: String @deprecated(reason: \"Use fullName\")
   }

   type Post implements Node {
     id: ID!
     title: String!
   }

   union SearchResult = User | Post

   type Query {
     user(lookup: UserLookup!): User
     users(filter: UserFilter = {status: ACTIVE, limit: 20}): [User!]!
     search(q: String!): [SearchResult!]!
   }

   type Mutation {
     deleteUser(id: ID!): Boolean!
   }")


(deftest sdl-full-definitions-and-bindings-test
  (testing "parses all GraphQL September 2026 SDL definitions and merges all Clojure bindings"
    (let [user-res (fn [_ _ _] nil)
          users-res (fn [_ _ _] [])
          search-res (fn [_ _ _] [])
          full-name-res (fn [_ _ p] (:name p))
          posts-batch (fn [_ _ parents] parents)
          delete-res (fn [_ _ _] true)
          resolve-node (fn [_ _] :User)
          resolve-search (fn [_ _] :User)
          pg-adapter (dummy-adapter)
          bindings {:scalars {:DateTime (dummy-scalar)}
                    :resolvers {:Query {:user user-res
                                        :users users-res
                                        :search search-res}
                                :User {:fullName full-name-res}
                                :Mutation {:deleteUser delete-res}}
                    :batch-resolvers {:User {:posts posts-batch}}
                    :resolve-type {:Node resolve-node
                                   :SearchResult resolve-search}
                    :policies {:admin-or-self [:or [:role :admin] [:self :id]]}
                    :auth {:Query {:user :allow}
                           :Mutation {:deleteUser [:role :admin]}
                           :User {:email {:auth :admin-or-self :on-deny :mask}}}
                    :requires {:User {:aiSummary [:id :email]}}
                    :list-max {:Query {:users 50}
                               :User {:posts 20}}
                    :adapters {:pg pg-adapter}
                    :adapter-meta {:types {:User {:adapter :pg :pg/table :users}}
                                   :fields {:Query {:users {:adapter :pg :pg/column :id}}}}
                    :auth-mode :fail-closed
                    :default-list-max 75
                    :introspection? false
                    :introspection-auth [:role :admin]}
          compiled (sdl/compile-sdl rich-sdl bindings)]
      (is (= 1 (:schema/version compiled)))
      (is (= :Query (:query-type compiled)))
      (is (= :Mutation (:mutation-type compiled)))
      (is (= :fail-closed (:auth-mode compiled)))
      (is (= 75 (:default-list-max compiled)))
      (is (false? (:introspection? compiled)))
      (is (= [:role :admin] (:introspection-auth compiled)))

      ;; Scalar with @specifiedBy
      (let [dt (schema/get-type compiled :DateTime)]
        (is (= :scalar (:kind dt)))
        (is (= "ISO-8601 timestamp" (:description dt)))
        (is (= "https://scalars.graphql.org/andimarek/date-time" (:specified-by-url dt))))

      ;; Interfaces & Unions with :resolve-type
      (is (identical? resolve-node (:resolve-type (schema/get-type compiled :Node))))
      (is (= [:Node] (:interfaces (schema/get-type compiled :Timestamped))))
      (is (identical? resolve-search (:resolve-type (schema/get-type compiled :SearchResult))))
      (is (= [:User :Post] (:members (schema/get-type compiled :SearchResult))))

      ;; Enum with @deprecated
      (let [vals (:values (schema/get-type compiled :Status))
            inactive (first (filter #(= :INACTIVE (:name %)) vals))]
        (is (= [:ACTIVE :INACTIVE :ARCHIVED] (mapv :name vals)))
        (is (true? (:deprecated? inactive)))
        (is (= "Use ARCHIVED" (:deprecation-reason inactive))))

      ;; @oneOf input & defaults on regular input
      (is (true? (:one-of? (schema/get-type compiled :UserLookup))))
      (let [uf (:fields (schema/get-type compiled :UserFilter))]
        (is (= :ACTIVE (get-in uf [:status :default])))
        (is (= ["a" "b"] (get-in uf [:tags :default])))
        (is (= 10 (get-in uf [:limit :default])))
        (is (true? (get-in uf [:note :has-default?])))
        (is (nil? (get-in uf [:note :default]))))

      ;; Object fields, resolvers, batch-resolvers, auth, requires, list-max, adapter-meta
      (is (identical? user-res (:resolve (schema/get-field compiled :Query :user))))
      (is (identical? full-name-res (:resolve (schema/get-field compiled :User :fullName))))
      (is (identical? posts-batch (:batch-resolve (schema/get-field compiled :User :posts))))
      (is (= :admin-or-self (:auth (schema/get-field compiled :User :email))))
      (is (= :mask (:on-deny (schema/get-field compiled :User :email))))
      (is (= #{:id} (:requires (schema/get-field compiled :User :email))))
      (is (= #{:id :email} (:requires (schema/get-field compiled :User :aiSummary))))
      (is (= 50 (:max (schema/get-field compiled :Query :users))))
      (is (= 20 (:max (schema/get-field compiled :User :posts))))
      (is (= 75 (:max (schema/get-field compiled :Query :search))))
      (is (true? (:deprecated? (schema/get-field compiled :User :legacyField))))
      (is (= "Use fullName" (:deprecation-reason (schema/get-field compiled :User :legacyField))))
      (is (= {:compiled-type :User :table :users}
             (:adapter-meta (schema/get-type compiled :User))))
      (is (= {:compiled-field [:Query :users] :column :id}
             (:adapter-meta (schema/get-field compiled :Query :users))))

      ;; Directive with repeatable and directives-on-directives metadata
      (let [tag-dir (get-in compiled [:directives :tag])]
        (is (true? (:repeatable? tag-dir)))
        (is (= [{:name :meta}] (:directives tag-dir)))
        (is (= [:FIELD_DEFINITION :OBJECT] (:locations tag-dir)))
        (is (= "default" (get-in tag-dir [:args :name :default])))))))


(deftest sdl-extensions-test
  (testing "supports schema, scalar, type, interface, union, enum, and input extensions (including forward extensions)"
    (let [ext-sdl
          "directive @tag(name: String!) on OBJECT | SCALAR | INTERFACE | UNION | ENUM | INPUT_OBJECT | SCHEMA

           extend type User implements Auditable @tag(name: \"ext\") {
             updatedAt: DateTime
           }

           extend schema @tag(name: \"root\") {
             mutation: RootMutation
           }

           schema {
             query: RootQuery
           }

           scalar DateTime
           extend scalar DateTime @specifiedBy(url: \"https://example.com/dt\") @tag(name: \"ts\")

           interface Node {
             id: ID!
           }

           interface Auditable {
             updatedAt: DateTime
           }

           extend interface Node @tag(name: \"iface\") {
             cursor: String
           }

           type User implements Node {
             id: ID!
             cursor: String
           }

           type Post implements Node {
             id: ID!
             cursor: String
             title: String!
           }

           type Comment implements Node {
             id: ID!
             cursor: String
             body: String!
           }

           union SearchResult = User | Post
           extend union SearchResult @tag(name: \"u\") = Comment

           enum Role {
             USER
           }
           extend enum Role @tag(name: \"e\") {
             ADMIN
           }

           input FindInput {
             id: ID
           }
           extend input FindInput @oneOf @tag(name: \"in\") {
             email: String
           }

           type RootQuery {
             me(find: FindInput): User
             role: Role
             search: [SearchResult!]!
           }

           type RootMutation {
             ping: Boolean!
           }"
          compiled (sdl/compile-sdl
                     ext-sdl
                     {:scalars {:DateTime (dummy-scalar)}
                      :resolvers {:RootQuery {:me (fn [_ _ _] nil)
                                              :role (fn [_ _ _] "USER")
                                              :search (fn [_ _ _] [])}
                                  :RootMutation {:ping (fn [_ _ _] true)}}
                      :auth {:RootMutation {:ping :allow}}})]
      (is (= :RootQuery (:query-type compiled)))
      (is (= :RootMutation (:mutation-type compiled)))
      (is (= [{:name :tag :args {:name "root"}}] (:schema-directives compiled)))
      (is (= "https://example.com/dt" (:specified-by-url (schema/get-type compiled :DateTime))))
      (is (= [:Node :Auditable] (:interfaces (schema/get-type compiled :User))))
      (is (some? (schema/get-field compiled :User :updatedAt)))
      (is (some? (schema/get-field compiled :Node :cursor)))
      (is (= [:User :Post :Comment] (:members (schema/get-type compiled :SearchResult))))
      (is (= [:USER :ADMIN] (mapv :name (:values (schema/get-type compiled :Role)))))
      (is (true? (:one-of? (schema/get-type compiled :FindInput))))
      (is (= #{:id :email} (set (keys (:fields (schema/get-type compiled :FindInput)))))))))


(deftest renamed-mutation-type-fail-closed-test
  (testing "fail-closed authorization applies to a renamed mutation root type"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"RootMutation.ping requires explicit :auth"
          (sdl/compile-sdl
            "schema { query: RootQuery mutation: RootMutation }
             type RootQuery { ok: Boolean }
             type RootMutation { ping: Boolean! }"
            {:resolvers {:RootQuery {:ok (fn [_ _ _] true)}
                         :RootMutation {:ping (fn [_ _ _] true)}}})))))


(deftest unbound-root-fields-validation-test
  (testing "rejects unbound Query fields by default"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Unbound root field Query\.hello"
          (sdl/compile-sdl "type Query { hello: String }"))))

  (testing "rejects unbound Mutation fields by default"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Unbound root field Mutation\.ping"
          (sdl/compile-sdl
            "type Query { ok: Boolean }
             type Mutation { ping: Boolean }"
            {:resolvers {:Query {:ok (fn [_ _ _] true)}}
             :auth {:Mutation {:ping :allow}}}))))

  (testing "rejects unbound fields on custom root types"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Unbound root field RootQuery\.ping"
          (sdl/compile-sdl
            "schema { query: RootQuery }
             type RootQuery { ping: String }"))))

  (testing "allows unbound root fields when :default-resolve? true is passed"
    (let [compiled (sdl/compile-sdl
                     "type Query { hello: String }"
                     {:default-resolve? true})]
      (is (= :String (:type (schema/get-field compiled :Query :hello))))))

  (testing "accepts root fields bound via :batch-resolvers or :adapter"
    (let [pg (dummy-adapter)
          compiled (sdl/compile-sdl
                     "type Query { a: String b: String }"
                     {:batch-resolvers {:Query {:a (fn [_ _ ps] ps)}}
                      :adapters {:pg pg}
                      :adapter-meta {:fields {:Query {:b {:adapter :pg}}}}})]
      (is (fn? (:batch-resolve (schema/get-field compiled :Query :a))))
      (is (= :pg (:adapter (schema/get-field compiled :Query :b))))))

  (testing "sdl->schema-def returns EDN without enforcing compile-time root bindings"
    (let [sd (sdl/sdl->schema-def "type Query { hello: String }")]
      (is (= :String (get-in sd [:types :Query :fields :hello :type]))))))


(deftest unsupported-and-error-cases-test
  (testing "rejects subscription root in schema definition"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Subscriptions are not supported"
          (sdl/sdl->schema-def
            "schema { query: Query subscription: Subscription }
             type Query { ok: Boolean }
             type Subscription { events: String }"))))

  (testing "rejects subscription root in extend schema"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Subscriptions are not supported"
          (sdl/sdl->schema-def
            "type Query { ok: Boolean }
             type Sub { events: String }
             extend schema { subscription: Sub }"))))

  (testing "rejects extending unknown type or mismatched extension kind"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Cannot extend unknown type Missing"
          (sdl/sdl->schema-def "type Query { ok: Boolean } extend type Missing { id: ID }")))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Cannot extend object type User as interface"
          (sdl/sdl->schema-def "type User { id: ID } extend interface User { name: String }"))))

  (testing "rejects duplicate types, fields, and enum values"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Duplicate type definition"
          (sdl/sdl->schema-def "type User { id: ID } type User { name: String }")))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Duplicate field 'id'"
          (sdl/sdl->schema-def "type User { id: ID } extend type User { id: ID }")))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Duplicate enum value 'A'"
          (sdl/sdl->schema-def "enum E { A } extend enum E { A }"))))

  (testing "rejects unknown targets in bindings"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Unknown field Query\.missing"
          (sdl/sdl->schema-def
            "type Query { ok: Boolean }"
            {:resolvers {:Query {:missing (fn [_ _ _] nil)}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"must be an :interface or :union"
          (sdl/sdl->schema-def
            "type Query { ok: Boolean }"
            {:resolve-type {:Query (fn [_ _] :Query)}}))))

  (testing "rejects :on-deny :mask on Non-Null field via compile-schema"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Cannot use :on-deny :mask on Non-Null"
          (sdl/compile-sdl
            "type Query { secret: String! }"
            {:resolvers {:Query {:secret (fn [_ _ _] "x")}}
             :auth {:Query {:secret {:auth [:role :admin] :on-deny :mask}}}})))))


(deftest sdl-round-trip-with-printer-test
  (testing "compile-sdl -> print-schema -> compile-sdl -> print-schema is stable and lossless"
    (let [bindings {:scalars {:DateTime (dummy-scalar)}
                    :default-resolve? true
                    :auth {:Mutation {:deleteUser [:role :admin]}}}
          compiled-1 (sdl/compile-sdl rich-sdl bindings)
          printed-1 (sdl-printer/print-schema compiled-1)
          compiled-2 (sdl/compile-sdl printed-1 bindings)
          printed-2 (sdl-printer/print-schema compiled-2)]
      (is (= printed-1 printed-2))
      (is (str/includes? printed-1 "scalar DateTime @specifiedBy(url: \"https://scalars.graphql.org/andimarek/date-time\")"))
      (is (str/includes? printed-1 "input UserLookup @oneOf"))
      (is (str/includes? printed-1 "directive @tag(name: String = \"default\") repeatable @meta on FIELD_DEFINITION | OBJECT"))
      (is (str/includes? printed-1 "type User implements Node & Timestamped @tag(name: \"core\")"))
      (is (str/includes? printed-1 "union SearchResult = User | Post"))
      (is (str/includes? printed-1 "INACTIVE @deprecated(reason: \"Use ARCHIVED\")"))
      (is (= (:query-type compiled-1) (:query-type compiled-2)))
      (is (= (:mutation-type compiled-1) (:mutation-type compiled-2)))
      (is (= (set (keys (:types compiled-1))) (set (keys (:types compiled-2)))))
      (is (= (set (keys (:directives compiled-1))) (set (keys (:directives compiled-2))))))))
