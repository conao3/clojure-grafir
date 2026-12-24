(ns grafir.gql.coerce-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.gql.coerce :as coerce]
    [grafir.gql.parser :as parser]))


(set! *warn-on-reflection* true)


(def ^:private test-schema
  {:scalars
   {:Date
    {:parse-literal (fn [ast]
                      (if (and (= :string (:kind ast))
                               (re-matches #"\d{4}-\d{2}-\d{2}" (:value ast)))
                        [:date (:value ast)]
                        :grafir/invalid))
     :parse-value (fn [v]
                    (if (and (string? v)
                             (re-matches #"\d{4}-\d{2}-\d{2}" v))
                      [:date v]
                      :grafir/invalid))
     :serialize (fn [v]
                  (if (and (vector? v) (= :date (first v)))
                    (second v)
                    :grafir/invalid))}}
   :types
   {:Status {:kind :enum
             :values [:ACTIVE :INACTIVE :ARCHIVED]}
    :UserFilter {:kind :input-object
                 :fields {:name {:type :String}
                          :limit {:type :Int :default 20}
                          :status {:type [:non-null :Status]}}}
    :UserLookup {:kind :input-object
                 :one-of? true
                 :fields {:id {:type :ID}
                          :email {:type :String}}}}})


(defn- coercion-error?
  [f]
  (try
    (f)
    false
    (catch clojure.lang.ExceptionInfo e
      (= :coercion (:grafir/error-kind (ex-data e))))))


(deftest builtin-scalar-coercion-test
  (testing "Int: 32-bit signed bounds and strict type checks"
    (is (= 0 (coerce/coerce-literal test-schema :Int (parser/parse-value "0"))))
    (is (= 2147483647 (coerce/coerce-literal test-schema :Int (parser/parse-value "2147483647"))))
    (is (= -2147483648 (coerce/coerce-literal test-schema :Int (parser/parse-value "-2147483648"))))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Int (parser/parse-value "2147483648"))))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Int (parser/parse-value "-2147483649"))))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Int (parser/parse-value "1.5"))))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Int (parser/parse-value "\"1\""))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Int true)))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Int (parser/parse-value "1.0")))))

  (testing "Int and ID variables: a number with an empty fractional part is an integer"
    (doseq [v [1 1.0 1.0M (float 1.0)]]
      (is (= 1 (coerce/coerce-input-value test-schema :Int v)) (pr-str v))
      (is (= "1" (coerce/coerce-input-value test-schema :ID v)) (pr-str v)))
    (is (= -2147483648 (coerce/coerce-input-value test-schema :Int -2147483648.0)))
    (doseq [v [1.5 1.5M 2147483648.0 1e300 ##NaN ##Inf "1"]]
      (is (coercion-error? #(coerce/coerce-input-value test-schema :Int v)) (pr-str v)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :ID 1.5))))

  (testing "Float: finite doubles, int->double coercion, rejects NaN/Infinity/booleans"
    (is (= 3.14 (coerce/coerce-literal test-schema :Float (parser/parse-value "3.14"))))
    (is (= 42.0 (coerce/coerce-literal test-schema :Float (parser/parse-value "42"))))
    (is (= 5.0 (coerce/coerce-input-value test-schema :Float 5)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Float Double/NaN)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Float Double/POSITIVE_INFINITY)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Float false)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Float "3.14"))))

  (testing "String, Boolean, ID"
    (is (= "hi" (coerce/coerce-literal test-schema :String (parser/parse-value "\"hi\""))))
    (is (coercion-error? #(coerce/coerce-literal test-schema :String (parser/parse-value "123"))))
    (is (= true (coerce/coerce-literal test-schema :Boolean (parser/parse-value "true"))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Boolean 1)))
    (is (= "abc" (coerce/coerce-literal test-schema :ID (parser/parse-value "\"abc\""))))
    (is (= "42" (coerce/coerce-literal test-schema :ID (parser/parse-value "42"))))
    (is (= "99" (coerce/coerce-input-value test-schema :ID 99)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :ID 1.5)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :ID true)))))


(deftest custom-scalar-and-serialization-test
  (testing "custom scalar bidirectional contract"
    (is (= [:date "2026-09-01"]
           (coerce/coerce-literal test-schema :Date (parser/parse-value "\"2026-09-01\""))))
    (is (= [:date "2026-09-01"]
           (coerce/coerce-input-value test-schema :Date "2026-09-01")))
    (is (= "2026-09-01"
           (coerce/serialize-scalar (get-in test-schema [:scalars :Date]) [:date "2026-09-01"])))
    (is (= "2026-09-01"
           (coerce/serialize-scalar test-schema :Date [:date "2026-09-01"])))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Date (parser/parse-value "\"bad\""))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Date "bad")))
    (is (coercion-error? #(coerce/serialize-scalar test-schema :Date "not-a-date"))))

  (testing "built-in scalar serialization"
    (is (= 10 (coerce/serialize-scalar :Int 10)))
    (is (= 10.0 (coerce/serialize-scalar :Float 10)))
    (is (= "42" (coerce/serialize-scalar :ID 42)))
    (is (nil? (coerce/serialize-scalar :String nil)))
    (is (coercion-error? #(coerce/serialize-scalar :Int 3000000000)))
    (is (coercion-error? #(coerce/serialize-scalar :Float Double/NaN)))))


(deftest enum-list-and-non-null-coercion-test
  (testing "enum coercion"
    (is (= "ACTIVE" (coerce/coerce-literal test-schema :Status (parser/parse-value "ACTIVE"))))
    (is (= "INACTIVE" (coerce/coerce-input-value test-schema :Status "INACTIVE")))
    (is (coercion-error? #(coerce/coerce-literal test-schema :Status (parser/parse-value "\"ACTIVE\""))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :Status "UNKNOWN"))))

  (testing "single-item-to-list coercion and null preservation"
    (is (= [1] (coerce/coerce-literal test-schema [:list :Int] (parser/parse-value "1"))))
    (is (= [1 2] (coerce/coerce-literal test-schema [:list :Int] (parser/parse-value "[1, 2]"))))
    (is (nil? (coerce/coerce-literal test-schema [:list :Int] (parser/parse-value "null"))))
    (is (= [7] (coerce/coerce-input-value test-schema [:list :Int] 7)))
    (is (nil? (coerce/coerce-input-value test-schema [:list :Int] nil)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema [:non-null [:list :Int]] nil)))
    (is (coercion-error? #(coerce/coerce-input-value test-schema [:list [:non-null :Int]] [1 nil])))))


(deftest input-object-and-one-of-coercion-test
  (testing "standard input object defaults, unknown fields, and required fields"
    (is (= {:status "ACTIVE" :limit 20}
           (coerce/coerce-literal test-schema :UserFilter (parser/parse-value "{status: ACTIVE}"))))
    (is (= {:name "Alice" :limit 5 :status "INACTIVE"}
           (coerce/coerce-input-value test-schema :UserFilter {"name" "Alice" "limit" 5 "status" "INACTIVE"})))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :UserFilter {:name "Alice"})))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :UserFilter {:status "ACTIVE" :extra 1})))
    (is (coercion-error? #(coerce/coerce-literal test-schema :UserFilter
                                                 (parser/parse-value "{status: ACTIVE, status: INACTIVE}")))))

  (testing "@oneOf input objects require exactly one non-null field"
    (is (= {:id "42"}
           (coerce/coerce-literal test-schema :UserLookup (parser/parse-value "{id: \"42\"}"))))
    (is (= {:email "a@b.com"}
           (coerce/coerce-input-value test-schema :UserLookup {:email "a@b.com"})))
    ;; 0 fields -> error
    (is (coercion-error? #(coerce/coerce-literal test-schema :UserLookup (parser/parse-value "{}"))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :UserLookup {})))
    ;; 2 fields -> error
    (is (coercion-error? #(coerce/coerce-literal test-schema :UserLookup
                                                 (parser/parse-value "{id: \"1\", email: \"a@b.com\"}"))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :UserLookup
                                                     {:id "1" :email "a@b.com"})))
    ;; 1 field with null value -> error
    (is (coercion-error? #(coerce/coerce-literal test-schema :UserLookup (parser/parse-value "{id: null}"))))
    (is (coercion-error? #(coerce/coerce-input-value test-schema :UserLookup {:id nil})))
    ;; 1 field via variable: absent or nil -> error, non-nil -> ok
    (is (= {:id "7"}
           (coerce/coerce-literal test-schema :UserLookup (parser/parse-value "{id: $x}") {"x" "7"})))
    (is (coercion-error? #(coerce/coerce-literal test-schema :UserLookup (parser/parse-value "{id: $x}") {})))
    (is (coercion-error? #(coerce/coerce-literal test-schema :UserLookup (parser/parse-value "{id: $x}") {"x" nil})))))


(deftest coerce-variable-values-test
  (testing "coerces operation variables with defaults, required checks, and omitted optional vars"
    (let [doc (parser/parse-document
                "query Q($id: ID!, $limit: Int = 10, $tag: String) { user(id: $id) { id } }")
          var-defs (:variable-definitions (first (:definitions doc)))]
      (is (= {"id" "42" "limit" 10}
             (coerce/coerce-variable-values test-schema var-defs {"id" 42})))
      (is (= {"id" "42" "limit" 5 "tag" nil}
             (coerce/coerce-variable-values test-schema var-defs {:id "42" :limit 5 :tag nil})))
      (is (coercion-error? #(coerce/coerce-variable-values test-schema var-defs {})))
      (is (coercion-error? #(coerce/coerce-variable-values test-schema var-defs {"id" nil})))
      (is (coercion-error? #(coerce/coerce-variable-values test-schema var-defs 123)))
      (is (coercion-error? #(coerce/coerce-variable-values test-schema var-defs [1]))))))


(deftest variable-coercion-single-parse-value-test
  (testing "FB-64: non-idempotent scalar :parse-value runs exactly once when coerced variable is substituted into AST literals"
    (let [parse-calls (atom 0)
          once-scalar {:parse-literal (fn [ast] {:wrapped (:value ast)})
                       :parse-value (fn [v]
                                      (swap! parse-calls inc)
                                      (when-not (string? v)
                                        (throw (IllegalArgumentException. "expected raw string, not already-parsed value")))
                                      {:wrapped v})
                       :serialize :wrapped}
          s {:scalars {:Token once-scalar}
             :types {:Holder {:kind :input-object
                              :fields {:tok {:type [:non-null :Token]}}}}}
          var-defs (:variable-definitions
                     (first (:definitions
                              (parser/parse-document "query Q($t: Token!, $ts: [Token!]!) { x }"))))
          coerced-vars (coerce/coerce-variable-values s var-defs {"t" "abc" "ts" ["d1" "d2"]})]
      (is (= 3 @parse-calls))
      (is (= {:wrapped "abc"}
             (coerce/coerce-literal s [:non-null :Token] (parser/parse-value "$t") coerced-vars)))
      (is (= [{:wrapped "abc"}]
             (coerce/coerce-literal s [:list [:non-null :Token]] (parser/parse-value "[$t]") coerced-vars)))
      (is (= [{:wrapped "d1"} {:wrapped "d2"}]
             (coerce/coerce-literal s [:non-null [:list [:non-null :Token]]] (parser/parse-value "$ts") coerced-vars)))
      (is (= {:tok {:wrapped "abc"}}
             (coerce/coerce-literal s :Holder (parser/parse-value "{tok: $t}") coerced-vars)))
      (is (= 3 @parse-calls))
      (is (coercion-error?
            #(coerce/coerce-literal s [:list [:non-null :Token]] (parser/parse-value "$ts") {"ts" [nil]}))))))
