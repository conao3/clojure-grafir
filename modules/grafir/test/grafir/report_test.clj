(ns grafir.report-test
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]))


(defn- unexpected-call
  [& _]
  (throw (AssertionError. "Planning called a resolver")))


(def ^:private compiled
  (grafir/compile-schema
    {:types {:User {:fields {:id {:type :ID}
                             :name {:type [:non-null :String] :resolve unexpected-call}
                             :email {:type :String :auth [:self :id] :on-deny :mask :requires [:id]}
                             :posts {:type [:list :User] :max 3 :batch-resolve unexpected-call}}}
             :Query {:fields {:users {:type [:list [:non-null :User]] :max 10
                                      :args {:limit {:type :Int} :filter {:type :String}}
                                      :resolve unexpected-call}
                              :grid {:type [:non-null [:list [:list [:non-null :User]]]]
                                     :max 2 :resolve unexpected-call}}}
             :Mutation {:fields {:save {:type [:non-null :User] :auth :allow :resolve unexpected-call}
                                 :edit {:type :User :auth [:role :admin] :resolve unexpected-call}}}}}))


(deftest review-without-execution-test
  (let [plan (grafir/explain compiled
                             "query Preview($q: String) {
                                people: users(limit: 4, filter: $q) {
                                  ...Card name @skip(if: true) posts { name }
                                }
                              }
                              fragment Card on User { email }"
                             {:variables {:q "secret-filter"} :ctx {:user-id "secret-id"}})
        report (grafir/plan-report plan)
        [users email posts name-field] (:fields report)]
    (is (= report (grafir/plan-report plan) (edn/read-string (pr-str report))))
    (is (nil? (meta report)))
    (is (not (str/includes? (pr-str report) "secret-")))
    (is (= {:type :query :name "Preview"} (:operation report)))
    (is (= (:plan/cost-bound plan) (:cost-bound report)))
    (is (= 3 (:depth report)))
    (is (= :allowed (:authorization report)))
    (is (= [{:path ["people" "email"] :type :User :field :email :static :dynamic :on-deny :mask}]
           (:checks report)))
    (testing "aliases survive, skipped fields and injected :requires keys stay out"
      (is (= [[:Query :users] [:User :email] [:User :posts] [:User :name]]
             (mapv :field (:fields report))))
      (is (= ["people"] (:path users)))
      (is (= ["people" :* "email"] (:null-at email)))
      (is (not (contains? email :step))))
    (testing "a batch step and a per-parent resolver have different fan-out"
      (is (= [:resolve :batch-resolve :resolve] (mapv :step [users posts name-field])))
      (is (true? (:batch? posts)))
      (is (= [1 4 4 12] (mapv :max-parents (:fields report))))
      (is (= ["people" :* "posts" :* "name"] (:path name-field)))
      (is (= ["people" :* "posts" :*] (:null-at name-field))))))


(deftest nested-list-boundaries-test
  (let [[_ a _ b] (:fields (grafir/plan-report (grafir/explain compiled "{ users { name } grid { name } }")))]
    (is (= ["users"] (:null-at a)))
    (is (= ["grid" :* :* "name"] (:path b)))
    (is (= ["grid" :*] (:null-at b)))
    (is (= 4 (:max-parents b)))))


(deftest mutation-report-test
  (let [query "mutation { a: save { email } b: edit { name } }"
        denied (grafir/plan-report (grafir/explain compiled query))
        allowed (grafir/plan-report (grafir/explain compiled query {:ctx {:roles #{:admin}}}))
        [_ email _ name-field] (:fields allowed)]
    (testing "a denied operation retains its shape without executable steps"
      (is (= :denied (:authorization denied)))
      (is (not-any? :step (:fields denied)))
      (is (not-any? :rollback-null-at (:fields denied))))
    (testing "ordinary bubbling and wrapped root failure can have different boundaries"
      (is (= ["a" "email"] (:null-at email)))
      (is (= [] (:rollback-null-at email)))
      (is (= ["b"] (:null-at name-field) (:rollback-null-at name-field))))))


(deftest unsupported-plan-test
  (is (thrown? clojure.lang.ExceptionInfo (grafir/plan-report {:plan/version 2}))))


(deftest report-matches-execution-test
  (let [s (grafir/compile-schema
            {:types {:Item {:fields {:id {:type :ID}
                                     :detail {:type :String
                                              :resolve (fn [_ _ _] (throw (ex-info "boom" {})))}}}
                     :Query {:fields {:ok {:type :Boolean :resolve (constantly true)}}}
                     :Mutation {:fields {:save {:type [:non-null :Item]
                                                :auth :allow :resolve (constantly {:id "1"})}}}}})
        p (grafir/explain s "mutation { update: save { id more: detail } }")
        detail (last (:fields (grafir/plan-report p)))
        plain (grafir/execute s p)
        wrapped (grafir/execute s p {:wrap-mutation (fn [_ _ thunk] (thunk))})]
    (is (= ["update" "more"] (:null-at detail) (-> plain :errors first :path)))
    (is (= {:update {:id "1" :more nil}} (:data plain)))
    (is (= [] (:rollback-null-at detail)))
    (is (contains? wrapped :data))
    (is (nil? (:data wrapped)))))


(deftest per-parent-vs-batch-test
  (doseq [loader [:resolve :batch-resolve]]
    (let [calls (atom 0)
          s (grafir/compile-schema
              {:types {:Item {:fields {:score {:type :Int
                                               loader (fn [_ _ parent]
                                                        (swap! calls inc)
                                                        (if (= loader :resolve)
                                                          (:n parent)
                                                          (mapv :n parent)))}}}
                       :Query {:fields {:items {:type [:list :Item] :max 3
                                                :resolve (constantly [{:n 1} {:n 2} {:n 3}])}}}}})
          p (grafir/explain s "{ items { score } }")
          row (last (:fields (grafir/plan-report p)))]
      (is (zero? @calls))
      (is (= loader (:step row)))
      (is (= 3 (:max-parents row)))
      (is (= [{:score 1} {:score 2} {:score 3}] (get-in (grafir/execute s p) [:data :items])))
      (is (= (if (= loader :resolve) (:max-parents row) 1) @calls)))))
