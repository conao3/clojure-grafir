(ns grafir.review-test
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as g]))


(set! *warn-on-reflection* true)


(defn- fail
  [& _]
  (throw (AssertionError. "Review executed a resolver")))


(defn- compile-board
  [errors loader]
  (g/compile-schema
    {:types {:Query {:fields {:users {:type [:list :User] :max 20 :resolve fail}}}
             :User {:fields {:score {:type :Int loader fail}}}
             :OverLimit {:fields {:limit {:type :Int}}}
             :RoundClosed {:fields {:reason {:type :String}}}
             :Mutation {:fields {:award {:type :User :errors errors :auth [:role :referee]
                                         :args {:note {:type :String}} :resolve fail}}}}}))


(def before (compile-board [:OverLimit] :batch-resolve))
(def after (compile-board [:OverLimit :RoundClosed] :resolve))


(def store
  (g/trusted-store before
                   {:board "query A { users { score } } query B { users { __typename } }"
                    :edit "mutation Update($note: String!) {
                             a: award(note: $note) { __typename ...Win ... on OverLimit { limit } }
                           } fragment Win on User { score }"}))


(def scenarios
  [{:label :ref :ctx {:roles #{:referee} :key "secret-key"}
    :variables {:note "secret-note"}}])


(deftest review-operations-test
  (let [opts {:scenarios scenarios}
        result (g/review-operations store after opts)
        [a b edit] (:checks result)]
    (is (= {:unchanged 3} (:summary (g/review-operations store before opts))))
    (is (= result (edn/read-string (pr-str result))))
    (is (not (str/includes? (pr-str result) "secret")))
    (is (= ["A" "B" "Update"] (mapv :operation [a b edit])))
    (is (= [:lost-batching] (:findings a)))
    (is (= :unchanged (:status b)))
    (is (= ["a"] (get-in edit [:unions 0 :path])))
    (is (= [:RoundClosed] (get-in edit [:unions 0 :newly-unselected])))
    (is (some #{:unselected-variant} (:findings edit)))
    (testing "unchanged plans can still exceed a fixed ceiling"
      (is (= [:over-budget] (-> (g/review-operations store before (assoc opts :budget {:step-calls 1}))
                                :checks first :findings))))
    (testing "missing inputs fail the baseline instead of passing silently"
      (is (= :invalid-baseline (-> (g/review-operations store before) :checks last :status))))
    (is (thrown? clojure.lang.ExceptionInfo (g/review-operations store after {:scenarios []})))))


(deftest variant-only-and-removal-test
  (let [candidate (compile-board [:OverLimit :RoundClosed] :batch-resolve)
        change (last (:checks (g/review-operations store candidate {:scenarios scenarios})))
        broken (g/compile-schema {:types {:Query {:fields {:other {:type :Int :resolve fail}}}}})
        review (g/review-operations store broken {:scenarios scenarios})]
    (is (nil? (:diff change)))
    (is (= [:unselected-variant] (:findings change)))
    (is (= {:incompatible 3} (:summary review)))
    (is (every? #(= :validation (:after-error %)) (:checks review)))
    (is (not (str/includes? (pr-str review) "secret")))))
