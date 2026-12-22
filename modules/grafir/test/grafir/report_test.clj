(ns grafir.report-test
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]))


(set! *warn-on-reflection* true)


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


(deftest plan-diff-projection-test
  (let [before (grafir/explain compiled "{ people: users(limit: 2, filter: \"secret-before\") { name } }")
        after (grafir/explain compiled "{ people: users(limit: 3, filter: \"secret-after\") { email posts { name } } }")
        diff (grafir/plan-diff before (assoc-in after [:plan/steps 0 :step/sql] "secret-sql"))]
    (is (= {:changed? false} (grafir/plan-diff before before)))
    (is (true? (:changed? diff)))
    (is (= diff (edn/read-string (pr-str diff))))
    (is (not (str/includes? (pr-str diff) "secret-")))
    (is (= {:before (:plan/cost-bound before)
            :after (:plan/cost-bound after)
            :delta (- (:plan/cost-bound after) (:plan/cost-bound before))}
           (:cost-bound diff)))
    (is (= {:before 2 :after 3 :delta 1} (:depth diff)))
    (is (= {:checks {:added [{:path ["people" "email"] :type :User :field :email
                              :on-deny :mask :static :dynamic}]}}
           (:authorization diff)))
    (is (= #{["people" :* "email"] ["people" :* "posts"] ["people" :* "posts" :* "name"]}
           (into #{} (map :path) (get-in diff [:fields :added]))))
    (is (= [["people" :* "name"]] (mapv :path (get-in diff [:fields :removed]))))
    (is (= [{:path ["people"] :changes {:list-max {:before 2 :after 3}}}]
           (get-in diff [:fields :changed]))))
  (let [before (grafir/explain compiled "{ users { label: id } }")
        after (grafir/explain compiled "{ users { label: name } }")
        change (first (get-in (grafir/plan-diff before after) [:fields :changed]))]
    (is (= ["users" :* "label"] (:path change)))
    (is (= {:before [:User :id] :after [:User :name]} (get-in change [:changes :field]))))
  (is (thrown? clojure.lang.ExceptionInfo
        (grafir/plan-diff (grafir/explain compiled "{ users { id } }") {:plan/version 2}))))


(deftest plan-diff-ignores-step-renumbering-test
  (let [before (grafir/explain compiled "{ users(filter: \"a\") { email posts { name } name } grid { name } }")
        after (grafir/explain compiled "{ grid { name } users(filter: \"b\") { name posts { name } email } }")]
    (is (not= (:plan/steps before) (:plan/steps after)))
    (is (= {:changed? false} (grafir/plan-diff before after)))))


(deftest plan-diff-keeps-inherited-type-branches-test
  (let [s (grafir/compile-sdl
            "type Info { label: String, extra: String }
             type Cat { info: Info }
             type Dog { info: Info }
             union Pet = Cat | Dog
             type Query { pets: [Pet] }"
            {:resolvers {:Query {:pets unexpected-call}}})
        before (grafir/explain s "{ pets { ... on Dog { detail: info { label } }
                                          ... on Cat { detail: info { label } } } }")
        after (grafir/explain s "{ pets { ... on Cat { detail: info { extra } }
                                         ... on Dog { detail: info { label } } } }")
        reordered (grafir/explain s "{ pets { ... on Dog { detail: info { label } }
                                             ... on Cat { detail: info { extra } } } }")
        diff (grafir/plan-diff before after)
        fields (:fields diff)
        branches [{:path ["pets" :* "detail"] :type-conditions [:Cat]}]]
    (is (= (pr-str diff) (pr-str (grafir/plan-diff before reordered))))
    (is (= [{:path ["pets" :* "detail" "extra"] :branches branches}]
           (mapv #(select-keys % [:path :branches]) (:added fields))))
    (is (= [{:path ["pets" :* "detail" "label"] :branches branches}]
           (mapv #(select-keys % [:path :branches]) (:removed fields))))
    (is (nil? (:changed fields)))))


(deftest plan-diff-batching-and-boundaries-test
  (let [sdl "type Item { score: Int!, } type Query { items: [Item] }"
        before (grafir/explain (grafir/compile-sdl sdl {:resolvers {:Query {:items unexpected-call}}
                                                        :batch-resolvers {:Item {:score unexpected-call}}})
                               "{ items { score } }")
        after (grafir/explain (grafir/compile-sdl (str/replace sdl "Int!" "Int")
                                                  {:resolvers {:Query {:items unexpected-call}
                                                               :Item {:score unexpected-call}}})
                              "{ items { score } }")
        diff (grafir/plan-diff before after)
        change (first (get-in diff [:fields :changed]))]
    (is (= ["items" :* "score"] (:path change)))
    (is (true? (:batching-regression? change)))
    (is (= {:before :batch-resolve :after :resolve} (get-in change [:changes :step])))
    (is (= {:before ["items" :*] :after ["items" :* "score"]} (get-in change [:changes :null-at])))
    (is (nil? (get-in (grafir/plan-diff after before) [:fields :changed 0 :batching-regression?]))))
  (let [query "mutation { b: edit { name } a: save { email } }"
        before (grafir/explain compiled query)
        after (grafir/explain compiled query {:ctx {:roles #{:admin}}})
        diff (grafir/plan-diff before after)
        email-change (some #(when (= ["a" "email"] (:path %)) %) (get-in diff [:fields :changed]))
        reordered (grafir/explain compiled "mutation { a: save { email } b: edit { name } }"
                                  {:ctx {:roles #{:admin}}})]
    (is (= {:before :denied :after :allowed} (get-in diff [:authorization :status])))
    (is (= {:before nil :after []} (get-in email-change [:changes :rollback-null-at])))
    (is (= {:changed? true :mutation-order {:before ["b" "a"] :after ["a" "b"]}}
           (grafir/plan-diff after reordered)))))
