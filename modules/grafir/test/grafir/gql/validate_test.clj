(ns grafir.gql.validate-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(set! *warn-on-reflection* true)


(def ^:private test-schema
  (schema/compile-schema
    {:auth-mode :permissive
     :directives {:tag {:locations [:FIELD :QUERY]
                        :repeatable? true
                        :args {:name {:type [:non-null :String]}}}
                  :once {:locations [:FIELD]
                         :repeatable? false
                         :args {}}}
     :types {:Role {:kind :enum
                    :values [:ADMIN :USER]}
             :Node {:kind :interface
                    :fields {:id {:type [:non-null :ID]}}}
             :User {:kind :object
                    :interfaces [:Node]
                    :fields {:id {:type [:non-null :ID]}
                             :name {:type [:non-null :String]}
                             :age {:type :Int}
                             :role {:type :Role}
                             :friends {:type [:list :User]
                                       :args {:limit {:type :Int :default 10}}}}}
             :Post {:kind :object
                    :interfaces [:Node]
                    :fields {:id {:type [:non-null :ID]}
                             :title {:type [:non-null :String]}
                             :author {:type :User}}}
             :SearchResult {:kind :union
                            :members [:User :Post]}
             :UserLookup {:kind :input-object
                          :one-of? true
                          :fields {:id {:type :ID}
                                   :email {:type :String}}}
             :UserFilter {:kind :input-object
                          :fields {:name {:type [:non-null :String]}
                                   :role {:type :Role}}}
             :Query {:fields {:user {:type :User
                                     :args {:id {:type [:non-null :ID]}}}
                              :findUser {:type :User
                                         :args {:by {:type [:non-null :UserLookup]}}}
                              :filterUsers {:type [:list :User]
                                            :args {:filter {:type [:non-null :UserFilter]}}}
                              :node {:type :Node
                                     :args {:id {:type [:non-null :ID]}}}
                              :search {:type [:list :SearchResult]
                                       :args {:q {:type :String}}}}}
             :Mutation {:fields {:renameUser {:type :User
                                              :args {:id {:type [:non-null :ID]}
                                                     :name {:type [:non-null :String]}}
                                              :resolve (constantly nil)}}}}}))


(defn- validate-str
  ([q]
   (validate/validate-document test-schema (parser/parse-document q)))
  ([q opts]
   (validate/validate-document test-schema (parser/parse-document q) opts)))


(deftest valid-documents-test
  (testing "valid query with fragments, variables, interfaces, unions, @oneOf, and introspection"
    (is (= [] (validate-str "{ user(id: \"1\") { id name __typename } }")))
    (is (= [] (validate-str "query GetUser($id: ID!) { user(id: $id) { ...UserFields } } fragment UserFields on User { id name }")))
    (is (= [] (validate-str "{ node(id: \"1\") { id ... on User { name } ... on Post { title } } }")))
    (is (= [] (validate-str "{ search(q: \"hi\") { __typename ... on User { name } ... on Post { title } } }")))
    (is (= [] (validate-str "{ findUser(by: { id: \"1\" }) { id } }")))
    (is (= [] (validate-str "{ __schema { types { name } } __type(name: \"User\") { name } }")))
    (is (= [] (validate-str "{ user(id: \"1\") @tag(name: \"a\") @tag(name: \"b\") { id } }")))
    (is (= [] (validate-str "{ user(id: \"1\") {} }")))))


(deftest executable-and-unsupported-features-test
  (testing "rejects SDL definitions in executable document"
    (let [errs (validate-str "type Foo { id: ID } query { user(id: \"1\") { id } }")]
      (is (seq errs))
      (is (some #(str/includes? (:message %) "non-executable") errs))))

  (testing "rejects subscription operations (REQ-n6kf2)"
    (let [errs (validate-str "subscription { user(id: \"1\") { id } }")]
      (is (seq errs))
      (is (some #(str/includes? (:message %) "Subscriptions are not supported") errs))))

  (testing "rejects @defer and @stream directives (REQ-n6kf2)"
    (let [errs1 (validate-str "{ user(id: \"1\") { ... @defer { name } } }")
          errs2 (validate-str "{ search @stream { __typename } }")]
      (is (some #(str/includes? (:message %) "@defer") errs1))
      (is (some #(str/includes? (:message %) "@stream") errs2)))))


(deftest operations-and-fragments-test
  (testing "unique operation names and lone anonymous operation"
    (is (seq (validate-str "query A { user(id: \"1\") { id } } query A { user(id: \"2\") { id } }")))
    (is (seq (validate-str "{ user(id: \"1\") { id } } query B { user(id: \"2\") { id } }"))))

  (testing "fragment rules: unique, known, unused, composite, possible, cycles"
    (is (seq (validate-str "query { user(id: \"1\") { ...F } } fragment F on User { id } fragment F on User { name }")))
    (is (seq (validate-str "query { user(id: \"1\") { ...Missing } }")))
    (is (seq (validate-str "query { user(id: \"1\") { id } } fragment Unused on User { name }")))
    (is (seq (validate-str "query { user(id: \"1\") { id } } fragment Bad on String { id }")))
    (is (seq (validate-str "query { user(id: \"1\") { ... on Post { title } } }")))
    ;; Direct and indirect fragment cycles (checked via grafir.kernel/has-cycle?)
    (let [cycle-errs (validate-str "query { user(id: \"1\") { ...A } }
                                    fragment A on User { ...B }
                                    fragment B on User { ...A }")]
      (is (seq cycle-errs))
      (is (some #(str/includes? (:message %) "within itself") cycle-errs)))))


(deftest fields-and-merging-test
  (testing "unknown field and leaf selection rules"
    (is (seq (validate-str "{ user(id: \"1\") { nonexistent } }")))
    (is (seq (validate-str "{ user(id: \"1\") { name { sub } } }")))
    (is (seq (validate-str "{ user(id: \"1\") }"))))

  (testing "overlapping fields can merge"
    (is (= [] (validate-str "{ user(id: \"1\") { id id } }")))
    (is (seq (validate-str "{ user(id: \"1\") { x: id x: name } }")))
    (is (seq (validate-str "{ a: user(id: \"1\") { id } a: user(id: \"2\") { id } }")))))


(deftest arguments-values-and-oneof-test
  (testing "known, unique, and required arguments"
    (is (seq (validate-str "{ user(id: \"1\", bad: 2) { id } }")))
    (is (seq (validate-str "{ user(id: \"1\", id: \"2\") { id } }")))
    (is (seq (validate-str "{ user { id } }"))))

  (testing "values of correct type and @oneOf input objects"
    (is (seq (validate-str "{ user(id: true) { id } }")))
    (is (seq (validate-str "{ filterUsers(filter: { name: \"A\", role: BOGUS }) { id } }")))
    (is (seq (validate-str "{ filterUsers(filter: { role: ADMIN }) { id } }")))
    ;; @oneOf must have exactly one non-null field
    (is (seq (validate-str "{ findUser(by: {}) { id } }")))
    (is (seq (validate-str "{ findUser(by: { id: \"1\", email: \"a@b\" }) { id } }")))
    (is (seq (validate-str "{ findUser(by: { id: null }) { id } }")))))


(deftest directives-and-variables-test
  (testing "directive location and uniqueness"
    (is (seq (validate-str "{ user(id: \"1\") @unknown { id } }")))
    (is (seq (validate-str "query @once { user(id: \"1\") { id } }")))
    (is (seq (validate-str "{ user(id: \"1\") @once @once { id } }"))))

  (testing "variable rules"
    (is (seq (validate-str "query($id: ID!, $id: ID!) { user(id: $id) { id } }")))
    (is (seq (validate-str "query($u: User) { user(id: \"1\") { id } }")))
    (is (seq (validate-str "query { user(id: $undef) { id } }")))
    (is (seq (validate-str "query($unused: Int) { user(id: \"1\") { id } }")))
    ;; Nullable variable in non-null position without default
    (is (seq (validate-str "query($id: ID) { user(id: $id) { id } }")))
    ;; Nullable variable WITH non-null default IS allowed
    (is (= [] (validate-str "query($id: ID = \"1\") { user(id: $id) { id } }")))))


(deftest dos-limits-test
  (testing "max-depth limit"
    (let [deep-q "{ user(id: \"1\") { friends { friends { id } } } }"]
      (is (= [] (validate-str deep-q {:max-depth 4})))
      (let [errs (validate-str deep-q {:max-depth 2})]
        (is (seq errs))
        (is (some #(str/includes? (:message %) "depth") errs)))))

  (testing "max-aliases limit"
    (let [q "{ a: user(id: \"1\") { id } b: user(id: \"2\") { id } c: user(id: \"3\") { id } }"]
      (is (= [] (validate-str q {:max-aliases 3})))
      (let [errs (validate-str q {:max-aliases 2})]
        (is (seq errs))
        (is (some #(str/includes? (:message %) "Alias") errs)))))

  (testing "max-errors stops early"
    (let [q "{ a b c d e f g h }"
          errs (validate-str q {:max-errors 3})]
      (is (= 3 (count errs))))))


(defn- fragment-doubling-doc
  [levels]
  (str "query { ...F" levels " }\n"
       "fragment F0 on Query { __typename }\n"
       (str/join "\n"
                 (for [i (range 1 (inc levels))]
                   (str "fragment F" i " on Query { ...F" (dec i) " ...F" (dec i) " }")))))


(deftest fragment-doubling-bomb-is-rejected-quickly
  (let [q (fragment-doubling-doc 30)
        doc (parser/parse-document q)]
    (testing "30-level fragment doubling finishes validation in under 1s"
      (let [t0 (System/nanoTime)
            fut (future (validate/validate-document test-schema doc))
            res (deref fut 1000 ::timeout)
            elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
        (when (= ::timeout res)
          (future-cancel fut))
        (is (not= ::timeout res) "Validation timed out on 30-level fragment doubling document")
        (is (< elapsed-ms 1000.0))))

    (testing "30-level fragment doubling finishes planning in under 1s"
      (let [t0 (System/nanoTime)
            fut (future (plan/explain test-schema doc {}))
            res (deref fut 1000 ::timeout)
            elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
        (when (= ::timeout res)
          (future-cancel fut))
        (is (not= ::timeout res) "Planning timed out on 30-level fragment doubling document")
        (is (< elapsed-ms 1000.0))))

    (testing "expired deadline aborts validation and planning"
      (let [expired (- (System/nanoTime) 1000000)]
        (is (thrown-with-msg?
              clojure.lang.ExceptionInfo #"Execution timed out"
              (validate/validate-document test-schema doc {:deadline-ns expired})))
        (is (thrown-with-msg?
              clojure.lang.ExceptionInfo #"Execution timed out"
              (plan/explain test-schema doc {:deadline-ns expired})))))))


(deftest fragment-alias-amplification-and-depth-cutoff-test
  (testing "same-depth multiple fragment spreads count all expanded aliases"
    (let [q (str "query {\n"
                 "  u1: user(id: \"1\") { ...F }\n"
                 "  u2: user(id: \"2\") { ...F }\n"
                 "}\n"
                 "fragment F on User { a1: id a2: name }")]
      (is (= [] (validate-str q {:max-aliases 6})))
      (let [errs (validate-str q {:max-aliases 5})]
        (is (seq errs))
        (is (some #(str/includes? (:message %) "Alias count exceeds") errs)))))

  (testing "30-level fragment doubling DAG with alias in leaf fragment exceeds :max-aliases"
    (let [q (str "query { ...F30 }\n"
                 "fragment F0 on Query { a: __typename }\n"
                 (str/join "\n"
                           (for [i (range 1 31)]
                             (str "fragment F" i " on Query { ...F" (dec i) " ...F" (dec i) " }"))))
          errs (validate-str q {:max-aliases 64})]
      (is (seq errs))
      (is (some #(str/includes? (:message %) "Alias count exceeds") errs))))

  (testing "validate-selection-set! stops recursing past :max-depth on deep AST"
    (let [leaf {:kind :selection-set
                :selections [{:kind :field :name "unknownBeyondMaxDepth" :arguments [] :directives [] :loc {:line 1 :column 1}}]}
          deep-sel (reduce (fn [sub _]
                             {:kind :selection-set
                              :selections [{:kind :field
                                            :name "friends"
                                            :arguments []
                                            :directives []
                                            :selection-set sub
                                            :loc {:line 1 :column 1}}]})
                           leaf
                           (range 200))
          doc {:kind :document
               :definitions [{:kind :operation-definition
                              :operation :query
                              :name nil
                              :variable-definitions []
                              :directives []
                              :selection-set {:kind :selection-set
                                              :selections [{:kind :field
                                                            :name "user"
                                                            :arguments [{:kind :argument
                                                                         :name "id"
                                                                         :value {:kind :string :value "1" :loc {:line 1 :column 1}}
                                                                         :loc {:line 1 :column 1}}]
                                                            :directives []
                                                            :selection-set deep-sel
                                                            :loc {:line 1 :column 1}}]}}]}
          errs (validate/validate-document test-schema doc {:max-depth 3})]
      (is (= 1 (count errs)))
      (is (str/includes? (:message (first errs)) "exceeds maximum allowed depth")))))


(deftest cyclic-fragment-dag-and-overlapping-fields-dos-test
  (testing "30-level two-width DAG combined with a self-cyclic fragment returns cycle error in under 1s"
    (let [layers 30
          q (str "query { ...A" layers " }\n"
                 "fragment A0 on Query { __typename }\n"
                 "fragment B0 on Query { __typename }\n"
                 (str/join "\n"
                           (for [i (range 1 (inc layers))
                                 prefix ["A" "B"]]
                             (str "fragment " prefix i " on Query { ...A" (dec i) " ...B" (dec i) " }")))
                 "\nfragment Z on Query { ...Z }")
          doc (parser/parse-document q)
          t0 (System/nanoTime)
          fut (future (validate/validate-document test-schema doc))
          res (deref fut 1000 ::timeout)
          elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
      (when (= ::timeout res)
        (future-cancel fut))
      (is (not= ::timeout res) "find-cyclic-fragments timed out on 30-level 2-width DAG + self-loop")
      (when (not= ::timeout res)
        (is (< elapsed-ms 1000.0))
        (is (some #(str/includes? (:message %) "Cannot spread fragment 'Z' within itself") res)))))

  (testing "9000 repeated identical fields within default lexer limits validate quickly and respect deadlines"
    (let [q (str "{ user(id: \"1\") { " (str/join " " (repeat 9000 "id")) " } }")
          doc (parser/parse-document q)
          t0 (System/nanoTime)
          fut (future (validate/validate-document test-schema doc))
          res (deref fut 1000 ::timeout)
          elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
      (when (= ::timeout res)
        (future-cancel fut))
      (is (= [] res))
      (is (< elapsed-ms 1000.0))
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"Execution timed out"
            (validate/validate-document test-schema doc {:deadline-ns (- (System/nanoTime) 1000000)}))))))


(deftest heterogeneous-merge-and-unused-fragment-test
  (let [hetero-schema
        (schema/compile-schema
          {:auth-mode :permissive
           :types {:Human {:kind :object
                           :fields {:name {:type :String}
                                    :handle {:type [:non-null :String]}}}
                   :Alien {:kind :object
                           :fields {:age {:type :Int}
                                    :codename {:type [:non-null :String]}}}
                   :Pet {:kind :interface
                         :fields {:petName {:type [:non-null :String]}}}
                   :Dog {:kind :object
                         :interfaces [:Pet]
                         :fields {:petName {:type [:non-null :String]}
                                  :rel {:type :Human}}}
                   :Cat {:kind :object
                         :interfaces [:Pet]
                         :fields {:petName {:type [:non-null :String]}
                                  :rel {:type :Alien}}}
                   :Query {:fields {:pet {:type :Pet}}}}})]
    (testing "detects conflicting leaf types across heterogeneous composite sub-selections"
      (let [q "{ pet { ... on Dog { rel { v: name } } ... on Cat { rel { v: age } } } }"
            errs (validate/validate-document hetero-schema (parser/parse-document q))]
        (is (seq errs))
        (is (some #(str/includes? (:message %) "Fields 'v' conflict because they return conflicting types") errs))))

    (testing "allows compatible leaf types with different field names on distinct concrete object parents"
      (let [q "{ pet { ... on Dog { rel { v: handle } } ... on Cat { rel { v: codename } } } }"
            errs (validate/validate-document hetero-schema (parser/parse-document q))]
        (is (= [] errs)))))

  (testing "reports unknown fields, bad arguments, and merge conflicts inside unused fragments"
    (let [q (str "query { user(id: \"1\") { id } }\n"
                 "fragment UnusedBad on User {\n"
                 "  doesNotExist\n"
                 "  friends(unknownArg: 1) { id }\n"
                 "  dup: id\n"
                 "  dup: age\n"
                 "}")
          errs (validate-str q)]
      (is (some #(str/includes? (:message %) "Fragment 'UnusedBad' is never used") errs))
      (is (some #(str/includes? (:message %) "Cannot query field 'doesNotExist' on type 'User'") errs))
      (is (some #(str/includes? (:message %) "Unknown argument 'unknownArg' on User.friends") errs))
      (is (some #(str/includes? (:message %) "Fields 'dup' conflict") errs)))))


(deftest custom-scalar-literal-variables-and-fragment-def-directives-test
  (let [s (schema/compile-schema
            {:auth-mode :permissive
             :scalars {:JSON {:parse-literal (fn [node]
                                               (when (= :variable (:kind node))
                                                 (throw (ex-info "unexpected raw variable" {})))
                                               node)
                              :parse-value identity
                              :serialize identity}}
             :directives {:fragMeta {:locations [:FRAGMENT_DEFINITION]
                                     :args {:tag {:type [:non-null :String]}}}}
             :types {:User {:kind :object
                            :fields {:id {:type [:non-null :ID]}}}
                     :Query {:fields {:log {:type :String
                                            :args {:payload {:type :JSON}}}
                                      :user {:type :User}}}}})]
    (testing "FB-65: variables nested inside custom scalar literals are tracked for defined/unused rules"
      (is (= []
             (validate/validate-document
               s (parser/parse-document
                   "query Q($x: Int!, $y: [String]) { log(payload: {a: $x, nested: [$y]}) }"))))
      (let [errs (validate/validate-document
                   s (parser/parse-document
                       "query Q($unused: Int) { log(payload: {a: $missing}) }"))]
        (is (some #(str/includes? (:message %) "Variable '$missing' is not defined") errs))
        (is (some #(str/includes? (:message %) "Variable '$unused' is never used") errs))))

    (testing "FB-65: variables in FRAGMENT_DEFINITION directives are tracked per spreading operation"
      (is (= []
             (validate/validate-document
               s (parser/parse-document
                   "query Q($t: String!) { user { ...U } }\nfragment U on User @fragMeta(tag: $t) { id }"))))
      (let [errs (validate/validate-document
                   s (parser/parse-document
                       "query Q { user { ...U } }\nfragment U on User @fragMeta(tag: $t) { id }"))]
        (is (some #(str/includes? (:message %) "Variable '$t' is not defined") errs)))
      (let [errs (validate/validate-document
                   s (parser/parse-document
                       "query Q($t: Int!) { user { ...U } }\nfragment U on User @fragMeta(tag: $t) { id }"))]
        (is (some #(str/includes? (:message %) "Variable '$t' is not allowed in this position") errs))))))
