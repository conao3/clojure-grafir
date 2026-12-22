(ns grafir.gql.parser-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.gql.lexer :as lexer]
    [grafir.gql.parser :as parser]))


(deftest lexer-basic-tokens-and-locations-test
  (testing "BOM, commas, comments, whitespace, punctuators, names, and accurate 1-based locations"
    (let [src "\uFEFF# leading comment\nquery, GetUser($id: ID!) {\n  user(id: $id) { ...Frag }\n}"
          tokens (lexer/tokenize src)]
      (is (= [:name :name :punctuator :punctuator :name :punctuator :name :punctuator :punctuator
              :punctuator :name :punctuator :name :punctuator :punctuator :name :punctuator
              :punctuator :punctuator :name :punctuator :punctuator :eof]
             (mapv :kind tokens)))
      (is (= {:line 2 :column 1} (:loc (first tokens))))
      (is (= "query" (:value (first tokens))))
      (is (= {:line 2 :column 8} (:loc (second tokens))))
      (is (= "GetUser" (:value (second tokens))))
      (let [spread (nth tokens 18)]
        (is (= "..." (:value spread)))
        (is (= {:line 3 :column 19} (:loc spread)))))))


(deftest lexer-numbers-test
  (testing "IntValue and FloatValue formats"
    (let [tokens (lexer/tokenize "0 -0 42 -123 3.14 -0.5 1e10 2E-3 1.5e+2")]
      (is (= [[:int "0"]
              [:int "-0"]
              [:int "42"]
              [:int "-123"]
              [:float "3.14"]
              [:float "-0.5"]
              [:float "1e10"]
              [:float "2E-3"]
              [:float "1.5e+2"]]
             (mapv (juxt :kind :value) (butlast tokens))))))

  (testing "invalid number syntax throws :syntax error with location"
    (doseq [bad ["01" "1." "1e" "1e+" "123abc" "1.2.3" "-a"]]
      (let [ex (try
                 (lexer/tokenize bad)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected syntax error for: " bad))
        (is (= :syntax (:grafir/error-kind (ex-data ex))))
        (is (seq (:locations (ex-data ex))))))))


(deftest lexer-strings-and-unicode-escapes-test
  (testing "single-line string escapes including \\uXXXX, surrogate pairs, and \\u{...}"
    (let [src "\"hello\\n\\t\\\"\\\\\\/\\b\\f\\r\\u0041\\uD83D\\uDE00\\u{1F680}\\u{A}\""
          tok (first (lexer/tokenize src))]
      (is (= :string (:kind tok)))
      (is (false? (:block? tok)))
      (is (= "hello\n\t\"\\/\b\f\rA\uD83D\uDE00\uD83D\uDE80\n" (:value tok)))))

  (testing "invalid unicode escapes and lone surrogates are rejected"
    (doseq [bad ["\"\\u123\"" "\"\\uD800\"" "\"\\uDC00\"" "\"\\u{}\"" "\"\\u{110000}\"" "\"\\u{D800}\"" "\"\\x\""]]
      (let [ex (try
                 (lexer/tokenize bad)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected syntax error for: " bad))
        (is (= :syntax (:grafir/error-kind (ex-data ex)))))))

  (testing "block string indentation stripping per GraphQL BlockStringValue spec"
    (let [src "\"\"\"\n    Hello,\n      World!\n\n    Yours,\n      GraphQL.\n  \"\"\""
          tok (first (lexer/tokenize src))]
      (is (= :string (:kind tok)))
      (is (true? (:block? tok)))
      (is (= "Hello,\n  World!\n\nYours,\n  GraphQL." (:value tok)))))

  (testing "block string escaped triple quotes"
    (let [src "\"\"\"\n  Contains \\\"\"\" quotes\n\"\"\""
          tok (first (lexer/tokenize src))]
      (is (= "Contains \"\"\" quotes" (:value tok))))))


(deftest lexer-dos-limits-test
  (testing "rejects oversized documents before scanning"
    (let [ex (try
               (lexer/tokenize "{ a b c }" {:max-doc-bytes 4})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :limit (:grafir/error-kind (ex-data ex))))
      (is (= :max-doc-bytes (:grafir/limit-kind (ex-data ex))))))

  (testing "rejects token floods before full parsing"
    (let [ex (try
               (lexer/tokenize "{ a b c d e f }" {:max-tokens 5})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :limit (:grafir/error-kind (ex-data ex))))
      (is (= :max-tokens (:grafir/limit-kind (ex-data ex)))))))


(deftest parser-executable-document-test
  (testing "shorthand anonymous query"
    (let [doc (parser/parse-document "{ hero { name } }")
          op (first (:definitions doc))]
      (is (= :document (:kind doc)))
      (is (= :operation-definition (:kind op)))
      (is (= :query (:operation op)))
      (is (true? (:shorthand? op)))
      (is (nil? (:name op)))
      (is (= "hero" (-> op :selection-set :selections first :name)))))

  (testing "September 2026 empty selection sets"
    (let [doc (parser/parse-document "query Empty { emptyField {} }")
          op (first (:definitions doc))
          field (first (get-in op [:selection-set :selections]))]
      (is (= [] (get-in field [:selection-set :selections]))))
    (let [doc (parser/parse-document "{}")
          op (first (:definitions doc))]
      (is (= [] (get-in op [:selection-set :selections])))))

  (testing "descriptions on operations, variables, and fragments (September 2025+ spec)"
    (let [src (str "\"Fetch user details\"\n"
                   "query GetUser(\n"
                   "  \"The user ID\"\n"
                   "  $id: ID! = \"1\" @custom\n"
                   ") @cached {\n"
                   "  u: user(id: $id) {\n"
                   "    ...UserFields\n"
                   "    ... on Admin @include(if: true) { permissions }\n"
                   "    ... @skip(if: false) { id }\n"
                   "  }\n"
                   "}\n"
                   "\"Shared user fields\"\n"
                   "fragment UserFields on User { id name }\n"
                   "subscription OnUser { userUpdated { id } }")
          doc (parser/parse-document src)
          [op frag sub] (:definitions doc)
          var-def (first (:variable-definitions op))]
      (is (= 3 (count (:definitions doc))))
      (is (= "Fetch user details" (:description op)))
      (is (= "GetUser" (:name op)))
      (is (= "The user ID" (:description var-def)))
      (is (= "id" (:name var-def)))
      (is (= {:kind :non-null-type :type {:kind :named-type :name "ID" :loc {:line 4 :column 8}} :loc {:line 4 :column 8}}
             (:type var-def)))
      (is (= "1" (get-in var-def [:default-value :value])))
      (is (= "Shared user fields" (:description frag)))
      (is (= "UserFields" (:name frag)))
      (is (= :subscription (:operation sub)))
      (let [u-field (first (get-in op [:selection-set :selections]))
            [spread inline-typed inline-untyped] (get-in u-field [:selection-set :selections])]
        (is (= "u" (:alias u-field)))
        (is (= "user" (:name u-field)))
        (is (= :fragment-spread (:kind spread)))
        (is (= :inline-fragment (:kind inline-typed)))
        (is (= "Admin" (:type-condition inline-typed)))
        (is (= :inline-fragment (:kind inline-untyped)))
        (is (nil? (:type-condition inline-untyped)))))))


(deftest parser-type-system-sdl-test
  (testing "full September 2026 SDL including extensions and directives on directives"
    (let [sdl (str "\"Main schema\"\n"
                   "schema { query: RootQuery mutation: RootMutation }\n"
                   "extend schema @meta\n"
                   "\"Timestamp scalar\"\n"
                   "scalar DateTime @specifiedBy(url: \"https://example.com/dt\")\n"
                   "extend scalar DateTime @custom\n"
                   "interface Node { id: ID! }\n"
                   "interface NamedNode implements Node { id: ID! name: String! }\n"
                   "extend interface Node @tagged\n"
                   "type User implements Node & NamedNode {\n"
                   "  id: ID!\n"
                   "  name: String!\n"
                   "  posts(limit: Int = 10): [Post!]!\n"
                   "}\n"
                   "extend type User { email: String }\n"
                   "union SearchResult = User | Post\n"
                   "extend union SearchResult = Comment\n"
                   "enum Status { ACTIVE INACTIVE @deprecated(reason: \"old\") }\n"
                   "extend enum Status { ARCHIVED }\n"
                   "input UserLookup @oneOf { id: ID email: String }\n"
                   "extend input UserLookup @audited\n"
                   "directive @meta on DIRECTIVE_DEFINITION | SCHEMA\n"
                   "directive @auth(role: String!) repeatable @meta on FIELD_DEFINITION | OBJECT\n")
          doc (parser/parse-type-system sdl)
          defs (:definitions doc)
          by-kind (group-by :kind defs)]
      (is (= :document (:kind doc)))
      (is (= 1 (count (:schema-definition by-kind))))
      (is (= 1 (count (:schema-extension by-kind))))
      (is (= 1 (count (:scalar-type-definition by-kind))))
      (is (= 1 (count (:scalar-type-extension by-kind))))
      (is (= 2 (count (:interface-type-definition by-kind))))
      (is (= 1 (count (:interface-type-extension by-kind))))
      (is (= 1 (count (:object-type-definition by-kind))))
      (is (= 1 (count (:object-type-extension by-kind))))
      (is (= 1 (count (:union-type-definition by-kind))))
      (is (= 1 (count (:union-type-extension by-kind))))
      (is (= 1 (count (:enum-type-definition by-kind))))
      (is (= 1 (count (:enum-type-extension by-kind))))
      (is (= 1 (count (:input-object-type-definition by-kind))))
      (is (= 1 (count (:input-object-type-extension by-kind))))
      (is (= 2 (count (:directive-definition by-kind))))
      ;; Verify September 2026 directives on directives
      (let [auth-dir (second (:directive-definition by-kind))]
        (is (= "auth" (:name auth-dir)))
        (is (true? (:repeatable? auth-dir)))
        (is (= ["meta"] (mapv :name (:directives auth-dir))))
        (is (= ["FIELD_DEFINITION" "OBJECT"] (:locations auth-dir))))))

  (testing "parse-type-system rejects executable definitions"
    (let [ex (try
               (parser/parse-type-system "query Q { a }")
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :syntax (:grafir/error-kind (ex-data ex)))))))


(deftest parser-values-and-errors-test
  (testing "parse-value handles nested lists, objects, enums, booleans, null, variables"
    (let [v (parser/parse-value "{a: [1, 2.5, \"x\", true, false, null, ACTIVE, $v]}")]
      (is (= :object (:kind v)))
      (is (= [:int :float :string :boolean :boolean :null :enum :variable]
             (mapv :kind (get-in v [:fields 0 :value :values]))))))

  (testing "const values reject variables"
    (let [ex (try
               (parser/parse-value "$x" {:const? true})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :syntax (:grafir/error-kind (ex-data ex))))))

  (testing "syntax error includes accurate line and column"
    (let [ex (try
               (parser/parse-document "query {\n  user(id: )\n}")
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :syntax (:grafir/error-kind (ex-data ex))))
      (is (= [{:line 2 :column 12}] (:locations (ex-data ex)))))))


(deftest parser-nesting-depth-limit-test
  (let [high-lexer-limits {:max-tokens 50000 :max-doc-bytes 262144}
        deep-selection (str (apply str (repeat 4000 "{a"))
                            (apply str (repeat 4000 "}")))
        deep-list-val (str "{ a(x: "
                           (apply str (repeat 4000 "["))
                           "1"
                           (apply str (repeat 4000 "]"))
                           ") }")
        deep-object-val (str "{ a(x: "
                             (apply str (repeat 2000 "{k:"))
                             "1"
                             (apply str (repeat 2000 "}"))
                             ") }")
        deep-type-ref (str "query($v: "
                           (apply str (repeat 4000 "["))
                           "Int"
                           (apply str (repeat 4000 "]"))
                           ") { a }")]
    (doseq [[label doc] [["selection-set" deep-selection]
                         ["list-value" deep-list-val]
                         ["object-value" deep-object-val]
                         ["type-ref" deep-type-ref]]]
      (testing (str "rejects deeply nested " label " with :limit before StackOverflowError")
        (let [ex (try
                   (parser/parse-document doc high-lexer-limits)
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex) (str "Expected limit ex-info for " label))
          (is (= :limit (:grafir/error-kind (ex-data ex))))
          (is (= :max-parse-depth (:grafir/limit-kind (ex-data ex)))))))))
