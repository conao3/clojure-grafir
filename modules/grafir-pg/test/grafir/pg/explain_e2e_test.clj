(ns grafir.pg.explain-e2e-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.pg.core :as grafir-pg]))


(deftest grafir-pg-offline-explain-e2e-test
  (let [s (grafir/compile-schema
            {:adapters {:pg (grafir-pg/adapter)}
             :policies {:is-admin [:role :admin]}
             :types {:PostFilter {:kind :input-object
                                  :fields {:status {:type :String}}}
                     :UserFilter {:kind :input-object
                                  :fields {:email {:type :String}
                                           :name {:type :String}}}
                     :Post {:kind :object
                            :adapter :pg
                            :pg/table :posts
                            :pg/pk :id
                            :pg/pk-type :int8
                            :fields {:id {:type [:non-null :ID] :pg/type :int8}
                                     :title {:type [:non-null :String] :pg/type :text}
                                     :status {:type :String :pg/type :text}}}
                     :User {:kind :object
                            :adapter :pg
                            :pg/table :users
                            :pg/pk :id
                            :pg/pk-type :int8
                            :pg/row-authz [:or :is-admin [:self :id]]
                            :fields {:id {:type [:non-null :ID] :pg/type :int8}
                                     :name {:type [:non-null :String] :pg/type :text}
                                     :email {:type :String
                                             :pg/type :text
                                             :auth [:or :is-admin [:self :id]]
                                             :on-deny :mask}
                                     :posts {:type [:list :Post]
                                             :max 20
                                             :pg/fk :user_id
                                             :pg/filters {:status {:column :status :op := :pg-type :text}}
                                             :args {:limit {:type :Int}
                                                    :filter {:type :PostFilter}}}}}
                     :Query {:fields {:users {:type [:list :User]
                                              :max 10
                                              :adapter :pg
                                              :pg/filters {:email {:column :email :op := :pg-type :text}
                                                           :name {:column :name :op := :pg-type :text}}
                                              :args {:limit {:type :Int}
                                                     :filter {:type :UserFilter}}}}}}})]
    (testing "offline explain produces parameterized root SELECT and child LATERAL batch SQL with CASE WHEN masking"
      (let [q "{ users(limit: 5, filter: { name: \"Alice\" }) { id name email posts(limit: 3, filter: { status: \"published\" }) { id title } } }"
            p (grafir/explain s q {:ctx {:user-id 7 :roles #{:user}}})
            steps (:plan/steps p)
            root-step (first steps)
            child-step (second steps)]
        (testing "plan reports expose batch structure without SQL or bound filter values"
          (let [report (grafir/plan-report p)
                [root child] (filter :step (:fields report))]
            (is (= :pg/root-select (:step root)))
            (is (= :pg/batch-select (:step child)))
            (is (true? (:batch? child)))
            (is (= 5 (:max-parents child)))
            (is (= 15 (:max-parents (last (:fields report)))))
            (is (not (re-find #"SELECT|Alice|published|:pg/sql" (pr-str report))))))
        (is (= 2 (count steps)))
        (is (= :pg/root-select (:step/kind root-step)))
        (is (= :pg (:step/adapter root-step)))
        (is (string? (first (:pg/sql root-step))))
        (is (str/includes? (first (:pg/sql root-step)) "CASE WHEN"))
        (is (str/includes? (first (:pg/sql root-step)) "\"users\""))
        (is (= :pg/batch-select (:step/kind child-step)))
        (is (= [(:step/id root-step)] (:step/depends-on child-step)))
        (is (str/includes? (first (:pg/sql child-step)) "LATERAL"))
        (is (str/includes? (first (:pg/sql child-step)) "\"posts\""))))

    (testing "filtering on a masked column is rejected at plan time (REQ-q3xy1)"
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo
            #"Cannot filter on masked column"
            (grafir/explain s "{ users(filter: { email: \"a@b.com\" }) { id name } }"
                            {:ctx {:user-id 7}}))))))
