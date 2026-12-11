(ns grafir.enum-values-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.exec :as exec]
    [grafir.schema.core :as schema]
    [grafir.schema.sdl :as sdl]))


(defn- enum-schema
  [mode seen]
  (schema/compile-schema
    (cond-> {:auth-mode :permissive
             :types {:Role {:kind :enum :values [:ADMIN :MEMBER]}
                     :Filter {:kind :input-object
                              :fields {:role {:type :Role :default :MEMBER}
                                       :roles {:type [:list :Role] :default [:ADMIN]}}}
                     :Query {:fields {:users {:type :String
                                              :args {:role {:type :Role :default :ADMIN}
                                                     :filter {:type :Filter :default {:role "ADMIN"}}}
                                              :resolve (fn [_ args _]
                                                         (reset! seen args)
                                                         "ok")}}}}}
      mode (assoc :enum-values mode))))


(deftest enum-values-string-mode-test
  (let [seen (atom nil)
        s (enum-schema nil seen)]
    (testing ":string is the default mode"
      (is (= :string (:enum-values s))))
    (testing "keyword :default values normalize to strings, matching client input"
      (exec/execute s "{ users }")
      (is (= {:role "ADMIN" :filter {:role "ADMIN" :roles ["ADMIN"]}} @seen))
      (exec/execute s "{ users(role: ADMIN, filter: {}) }")
      (is (= {:role "ADMIN" :filter {:role "MEMBER" :roles ["ADMIN"]}} @seen))
      (exec/execute s "query Q($r: Role) { users(role: $r) }" {:variables {"r" "ADMIN"}})
      (is (= "ADMIN" (:role @seen))))
    (testing "introspection keeps the declared default as an enum literal"
      (let [res (exec/execute s "{ __type(name: \"Query\") { fields { args { name defaultValue } } } }")]
        (is (= #{{:name "role" :defaultValue "ADMIN"}
                 {:name "filter" :defaultValue "{role: \"ADMIN\"}"}}
               (set (get-in res [:data :__type :fields 0 :args]))))))))


(deftest enum-values-keyword-mode-test
  (let [seen (atom nil)
        s (enum-schema :keyword seen)]
    (testing "literals, variables, and defaults all coerce to keywords"
      (exec/execute s "{ users }")
      (is (= {:role :ADMIN :filter {:role :ADMIN :roles [:ADMIN]}} @seen))
      (exec/execute s "{ users(role: MEMBER, filter: {roles: [MEMBER]}) }")
      (is (= {:role :MEMBER :filter {:role :MEMBER :roles [:MEMBER]}} @seen))
      (exec/execute s "query Q($r: Role, $f: Filter) { users(role: $r, filter: $f) }"
                    {:variables {"r" "ADMIN" "f" {"role" "MEMBER"}}})
      (is (= {:role :ADMIN :filter {:role :MEMBER :roles [:ADMIN]}} @seen))
      (exec/execute s "query Q($r: Role = MEMBER) { users(role: $r) }")
      (is (= :MEMBER (:role @seen)))))
  (testing "an invalid :enum-values option fails compilation"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid :enum-values"
          (schema/compile-schema {:enum-values :symbol
                                  :types {:Query {:fields {:a {:type :String}}}}}))))
  (testing "SDL bindings pass :enum-values through"
    (is (= :keyword (:enum-values (sdl/compile-sdl "type Query { a: String }"
                                                   {:enum-values :keyword
                                                    :auth-mode :permissive
                                                    :default-resolve? true}))))))
