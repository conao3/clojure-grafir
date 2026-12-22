(ns grafir.gql.sdl-printer-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.gql.parser :as parser]
    [grafir.gql.sdl-printer :as sdl-printer]))


(def ^:private sample-compiled-schema
  {:scalars
   {:DateTime {:description "ISO-8601 timestamp"
               :specified-by "https://scalars.graphql.org/andimarek/date-time"}}
   :directives
   {:meta {:locations [:DIRECTIVE_DEFINITION :OBJECT]}
    :auth {:description "Declarative auth rule"
           :args {:role {:type [:non-null :String]}}
           :repeatable? true
           :directives [{:name :meta}]
           :locations [:FIELD_DEFINITION :OBJECT]}}
   :types
   {:__Schema {:kind :object :fields {:types {:type [:list :String]}}}
    :Node {:kind :interface
           :description "Relay-style node"
           :fields {:id {:type [:non-null :ID]}}}
    :Status {:kind :enum
             :values [{:name :ACTIVE}
                      {:name :INACTIVE :deprecated "Use ARCHIVED"}
                      {:name :ARCHIVED}]}
    :UserLookup {:kind :input-object
                 :one-of? true
                 :fields {:id {:type :ID}
                          :email {:type :String}}}
    :User {:kind :object
           :interfaces [:Node]
           :directives [{:name :auth :args {:role "member"}}]
           :fields {:id {:type [:non-null :ID]}
                    :email {:type :String :description "Contact email"}
                    :passwordHash {:type :String :internal? true}
                    :secretNote {:type :String :exposed? false}
                    :status {:type [:non-null :Status]}}}
    :Post {:kind :object
           :fields {:id {:type [:non-null :ID]}
                    :title {:type [:non-null :String]}}}
    :SearchResult {:kind :union
                   :types [:User :Post]}
    :Query {:kind :object
            :fields {:user {:type :User
                            :args {:lookup {:type [:non-null :UserLookup]}
                                   :limit {:type :Int :default 25}}}
                     :search {:type [:non-null [:list [:non-null :SearchResult]]]}}}}})


(deftest print-schema-omits-builtins-and-internal-fields-test
  (let [sdl (sdl-printer/print-schema sample-compiled-schema)]
    (testing "omits introspection types and internal/unexposed fields"
      (is (not (str/includes? sdl "__Schema")))
      (is (not (str/includes? sdl "passwordHash")))
      (is (not (str/includes? sdl "secretNote"))))

    (testing "prints custom scalar with @specifiedBy, @oneOf input, @deprecated, and directives on directives"
      (is (str/includes? sdl "scalar DateTime @specifiedBy(url: \"https://scalars.graphql.org/andimarek/date-time\")"))
      (is (str/includes? sdl "input UserLookup @oneOf"))
      (is (str/includes? sdl "INACTIVE @deprecated(reason: \"Use ARCHIVED\")"))
      (is (str/includes? sdl "directive @auth(role: String!) repeatable @meta on FIELD_DEFINITION | OBJECT")))

    (testing "is deterministic across repeated calls"
      (is (= sdl (sdl-printer/print-schema sample-compiled-schema))))

    (testing "round-trips cleanly through grafir.gql.parser/parse-type-system"
      (let [ast (parser/parse-type-system sdl)
            kinds (frequencies (map :kind (:definitions ast)))]
        (is (= :document (:kind ast)))
        (is (= 1 (:scalar-type-definition kinds)))
        (is (= 1 (:interface-type-definition kinds)))
        (is (= 1 (:enum-type-definition kinds)))
        (is (= 1 (:input-object-type-definition kinds)))
        (is (= 1 (:union-type-definition kinds)))
        (is (= 3 (:object-type-definition kinds)))
        (is (= 2 (:directive-definition kinds)))))))


(deftest print-schema-custom-roots-test
  (testing "emits schema block when non-default root operation names are used"
    (let [sdl (sdl-printer/print-schema
                {:schema {:query :RootQuery :mutation :RootMutation}
                 :types {:RootQuery {:kind :object :fields {:ping {:type :String}}}
                         :RootMutation {:kind :object :fields {:pong {:type :String}}}}})
          ast (parser/parse-type-system sdl)]
      (is (str/includes? sdl "schema {\n  query: RootQuery\n  mutation: RootMutation\n}"))
      (is (= :schema-definition (:kind (first (:definitions ast))))))))


(deftest print-type-and-value-test
  (is (= "[String!]!" (sdl-printer/print-type [:non-null [:list [:non-null :String]]])))
  (is (= "42" (sdl-printer/print-value 42)))
  (is (= "\"a\\\"b\\nc\"" (sdl-printer/print-value "a\"b\nc")))
  (is (= "ACTIVE" (sdl-printer/print-value "ACTIVE" sample-compiled-schema :Status)))
  (is (= "{a: 1, b: \"x\"}" (sdl-printer/print-value {:b "x" :a 1}))))


(defn- roundtrip-description
  [desc]
  (let [sdl (sdl-printer/print-schema
              {:types {:Box {:kind :object
                             :description desc
                             :fields {:v {:type :String
                                          :description desc}}}}})
        tdef (first (:definitions (parser/parse-type-system sdl)))
        fdef (first (:fields tdef))]
    [(:description tdef) (:description fdef)]))


(deftest description-edge-cases-roundtrip-test
  (doseq [desc ["hello\\"
                "\"\"\""
                "\\\"\"\""
                "  leading spaces"
                "\tleading tab"
                "  indented1\n  indented2"
                "line1\n  line2"
                "  line1\nline2"
                "\nleading blank line"
                "trailing blank line\n"
                "a\n   \nb"
                "carriage\rreturn"
                "control\u0000\u0007\u001fchars"
                ""
                "   "
                "quoteEnd\""
                "twoQuotes\"\""]]
    (is (= [desc desc] (roundtrip-description desc)) (pr-str desc))))


(def ^:private gen-description
  (gen/fmap
    #(apply str %)
    (gen/vector
      (gen/frequency
        [[10 gen/char-ascii]
         [4 (gen/elements [\" \\ \newline \return \tab \space])]
         [2 (gen/elements [\u0000 \u0007 \u000b \u001f \u3042 \u6f22])]
         [2 (gen/return "\"\"\"")]]))))


(defspec description-print-parse-roundtrip-prop 200
  (prop/for-all [desc gen-description]
                (= [desc desc] (roundtrip-description desc))))
