(ns grafir.sdl-roundtrip-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.schema.core :as schema]))


(def ^:private uuid-scalar
  {:parse-literal (fn [node] (:value node))
   :parse-value identity
   :serialize str
   :specified-by-url "https://tools.ietf.org/html/rfc4122"})


(def ^:private edn-schema
  {:auth-mode :permissive
   :scalars {:UUID uuid-scalar}
   :types {:Lookup {:kind :input-object
                    :one-of? true
                    :fields {:id {:type :ID}
                             :email {:type :String}}}
           :User {:kind :object
                  :fields {:id {:type [:non-null :ID]}
                           :uuid {:type :UUID}
                           :name {:type :String}
                           :passwordHash {:type :String :internal? true}
                           :secretNote {:type :String :exposed? false}}}
           :Query {:fields {:user {:type :User
                                   :args {:by {:type [:non-null :Lookup]}
                                          :lang {:type :String}
                                          :limit {:type :Int :default 10}}
                                   :resolve (fn [_ _ _] nil)}}}}})


(deftest compile-print-compile-roundtrip-test
  (testing "print-sdl of an EDN-compiled schema parses back with compile-sdl"
    (let [compiled (grafir/compile-schema edn-schema)
          sdl (grafir/print-sdl compiled)
          recompiled (grafir/compile-sdl sdl {:scalars {:UUID uuid-scalar}
                                              :default-resolve? true
                                              :auth-mode :permissive})]
      (testing "args without defaults print without = null"
        (is (str/includes? sdl "lang: String"))
        (is (not (str/includes? sdl "= null")))
        (is (str/includes? sdl "limit: Int = 10")))
      (testing "@oneOf and @specifiedBy survive"
        (is (str/includes? sdl "@oneOf"))
        (is (str/includes? sdl "@specifiedBy(url: \"https://tools.ietf.org/html/rfc4122\")"))
        (is (true? (:one-of? (schema/get-type recompiled :Lookup))))
        (is (= "https://tools.ietf.org/html/rfc4122"
               (:specified-by-url (schema/get-type recompiled :UUID)))))
      (testing "internal and unexposed fields are omitted"
        (is (not (str/includes? sdl "passwordHash")))
        (is (not (str/includes? sdl "secretNote")))
        (is (nil? (schema/get-field recompiled :User :passwordHash))))
      (testing "argument defaults round-trip"
        (let [args (:args (schema/get-field recompiled :Query :user))]
          (is (false? (get-in args [:lang :has-default?])))
          (is (not (contains? (:lang args) :default)))
          (is (= 10 (get-in args [:limit :default])))))
      (testing "printing is a fixed point"
        (is (= sdl (grafir/print-sdl recompiled)))))))


(deftest internal-fields-hidden-from-clients-test
  (let [compiled (grafir/compile-schema edn-schema)]
    (testing "introspection omits internal and unexposed fields"
      (let [res (grafir/execute compiled "{ __type(name: \"User\") { fields { name } } }")]
        (is (= #{"id" "uuid" "name"}
               (set (map :name (get-in res [:data :__type :fields])))))))
    (testing "queries cannot select internal fields"
      (is (seq (:errors (grafir/execute compiled "{ user(by: {id: \"1\"}) { passwordHash } }")))))))
