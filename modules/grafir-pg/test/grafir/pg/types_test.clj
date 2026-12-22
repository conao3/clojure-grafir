(ns grafir.pg.types-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.pg.types :as types])
  (:import
    (java.sql
      Timestamp)
    (java.time
      Instant
      OffsetDateTime
      ZoneOffset)
    (java.util
      UUID)
    (org.postgresql.util
      PGobject)))


(set! *warn-on-reflection* true)


(deftest identifier-validation-test
  (testing "accepts valid SQL identifiers"
    (is (types/valid-ident? :users))
    (is (types/valid-ident? "post_tags"))
    (is (types/valid-ident? "_t1"))
    (is (= "\"users\"" (types/quote-ident :users)))
    (is (= "\"public\".\"users\"" (types/quote-table {:schema :public :table :users})))
    (is (= "\"_t\".\"email\"" (types/quote-qualified :_t :email))))

  (testing "rejects invalid and injectable SQL identifiers"
    (doseq [bad ["users; DROP TABLE users--"
                 "users\" OR 1=1"
                 "public.users"
                 "user-name"
                 "1abc"
                 ""
                 " "
                 :ns/col
                 nil
                 123]]
      (is (not (types/valid-ident? bad)) (str "Should reject: " (pr-str bad)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid SQL identifier"
            (types/quote-ident bad))))))


(deftest pg-type-validation-and-mapping-test
  (testing "accepts all supported scalar, array, and enum PostgreSQL types"
    (doseq [[pg-type expected-sql expected-gql]
            [[:uuid "uuid" :ID]
             [:timestamptz "timestamptz" :String]
             [:numeric "numeric" :Float]
             [:jsonb "jsonb" :String]
             [:text "text" :String]
             [:varchar "varchar" :String]
             [:int4 "int4" :Int]
             [:int8 "int8" :String]
             [:float8 "float8" :Float]
             [:bool "bool" :Boolean]
             [[:array :text] "text[]" [:list :String]]
             [[:array :uuid] "uuid[]" [:list :ID]]
             [[:pg-enum :post_status] "\"post_status\"" :post_status]
             [[:array [:pg-enum :post_status]] "\"post_status\"[]" [:list :post_status]]]]
      (is (= pg-type (types/validate-pg-type! pg-type)))
      (is (= expected-sql (types/pg-type-sql pg-type)))
      (is (= expected-gql (types/pg-type->graphql-type pg-type)))))

  (testing "rejects unknown or malformed PostgreSQL types at compile time"
    (doseq [bad [:bytea
                 :xml
                 :json
                 :unknown
                 [:array [:array :text]]
                 [:array :unknown]
                 [:pg-enum "bad;enum"]
                 [:bogus :text]
                 "text"
                 nil]]
      (is (thrown? clojure.lang.ExceptionInfo
            (types/validate-pg-type! bad))
          (str "Should reject PG type: " (pr-str bad))))))


(deftest encode-and-decode-values-test
  (let [u (UUID/fromString "11111111-2222-3333-4444-555555555555")
        inst (Instant/parse "2026-04-01T12:30:00Z")
        odt (OffsetDateTime/ofInstant inst ZoneOffset/UTC)]
    (testing "uuid encode/decode"
      (is (= u (types/encode-param :uuid (str u))))
      (is (= u (types/decode-value :uuid u)))
      (is (= u (types/decode-value :uuid (str u)))))

    (testing "timestamptz encode/decode"
      (is (= odt (types/encode-param :timestamptz inst)))
      (is (= odt (types/encode-param :timestamptz "2026-04-01T12:30:00Z")))
      (is (= inst (types/decode-value :timestamptz (Timestamp/from inst))))
      (is (= inst (types/decode-value :timestamptz odt))))

    (testing "numeric encode/decode"
      (is (= 12.34M (types/encode-param :numeric "12.34")))
      (is (= 12.34M (types/decode-value :numeric 12.34M))))

    (testing "jsonb encode/decode produces Clojure data with no raw JSON passthrough"
      (let [pg-obj (types/encode-param :jsonb {:theme "dark" :count 3})]
        (is (instance? PGobject pg-obj))
        (is (= "jsonb" (.getType ^PGobject pg-obj)))
        (is (= {:theme "dark" :count 3} (types/decode-value :jsonb pg-obj)))))

    (testing "pg-enum encode/decode"
      (let [pg-obj (types/encode-param [:pg-enum :post_status] :published)]
        (is (instance? PGobject pg-obj))
        (is (= "post_status" (.getType ^PGobject pg-obj)))
        (is (= "published" (.getValue ^PGobject pg-obj)))
        (is (= :published (types/decode-value [:pg-enum :post_status] pg-obj)))))

    (testing "array offline wrapper and vector decoding"
      (let [arr (types/encode-param [:array :text] ["a" "b"])]
        (is (types/pg-array? arr))
        (is (= :text (:elem-type arr)))
        (is (= ["a" "b"] (:values arr))))
      (is (= [1 2 3] (types/decode-value [:array :int4] (into-array Integer [(int 1) (int 2) (int 3)])))))

    (testing "decode-row decodes typed fields into plain Clojure map"
      (let [pg-json (doto (PGobject.)
                      (.setType "jsonb")
                      (.setValue "{\"role\":\"admin\"}"))
            row {:id (str u)
                 :created_at (Timestamp/from inst)
                 :score 99.50M
                 :metadata pg-json
                 :status "published"
                 :tags (into-array String ["clj" "pg"])
                 :active true
                 :email nil}
            decoded (types/decode-row row {:id :uuid
                                           :created_at :timestamptz
                                           :score :numeric
                                           :metadata :jsonb
                                           :status [:pg-enum :post_status]
                                           :tags [:array :text]
                                           :active :bool
                                           :email :text})]
        (is (= {:id u
                :created_at inst
                :score 99.50M
                :metadata {:role "admin"}
                :status :published
                :tags ["clj" "pg"]
                :active true
                :email nil}
               decoded))))))
