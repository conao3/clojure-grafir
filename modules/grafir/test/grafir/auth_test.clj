(ns grafir.auth-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.auth :as auth]))


(deftest validate-rule-test
  (testing "accepts valid declarative predicates"
    (is (= :allow (auth/validate-rule :allow)))
    (is (= :deny (auth/validate-rule :deny)))
    (is (= true (auth/validate-rule true)))
    (is (= false (auth/validate-rule false)))
    (is (= [:role :admin] (auth/validate-rule [:role :admin])))
    (is (= [:self :id] (auth/validate-rule [:self :id])))
    (is (= [:= :tenant-id :ctx/tenant-id]
           (auth/validate-rule [:= :tenant-id :ctx/tenant-id])))
    (is (= [:and [:role :user] [:or [:role :admin] [:self :owner-id]]]
           (auth/validate-rule [:and [:role :user] [:or [:role :admin] [:self :owner-id]]])))
    (is (= [:not [:role :banned]] (auth/validate-rule [:not [:role :banned]])))
    (let [f (fn [_ _] true)]
      (is (= [:fn f] (auth/validate-rule [:fn f])))))

  (testing "validates named policies and rejects unknown or cyclic policies"
    (let [policies {:is-admin [:role :admin]
                    :admin-or-self [:or :is-admin [:self :id]]}]
      (is (= :admin-or-self (auth/validate-rule :admin-or-self policies))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown authorization policy"
          (auth/validate-rule :missing-policy {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cyclic authorization policy"
          (auth/validate-rule :a {:a :b :b :a}))))

  (testing "rejects malformed predicates"
    (doseq [bad [nil 42 "allow" [:unknown :x] [:role] [:role "admin"]
                 [:self] [:self :ctx/user-id] [:= :a] [:= :a :b :c]
                 [:and] [:or] [:not] [:not :allow :deny] [:fn :not-a-fn]]]
      (is (thrown? clojure.lang.ExceptionInfo (auth/validate-rule bad))
          (str "Expected invalid rule to throw: " (pr-str bad))))))


(deftest static-eval-test
  (testing "evaluates static rules and performs partial evaluation"
    (is (= :allow (auth/static-eval :allow {})))
    (is (= :allow (auth/static-eval true {})))
    (is (= :deny (auth/static-eval :deny {})))
    (is (= :deny (auth/static-eval false {})))

    (is (= :allow (auth/static-eval [:role :admin] {:roles #{:admin}})))
    (is (= :allow (auth/static-eval [:role :admin] {:auth/roles #{:admin}})))
    (is (= :deny (auth/static-eval [:role :admin] {:roles #{:user}})))

    ;; Partial evaluation of :or
    (let [rule [:or [:role :admin] [:self :id]]]
      (is (= :allow (auth/static-eval rule {:roles #{:admin}})))
      (is (= :dynamic (auth/static-eval rule {:roles #{:user} :user-id "u1"})))
      (is (= [:self :id] (auth/simplify-rule rule {:roles #{:user} :user-id "u1"}))))

    ;; Partial evaluation of :and
    (let [rule [:and [:role :admin] [:self :id]]]
      (is (= :deny (auth/static-eval rule {:roles #{:user}})))
      (is (= :dynamic (auth/static-eval rule {:roles #{:admin}})))
      (is (= [:self :id] (auth/simplify-rule rule {:roles #{:admin}}))))

    ;; Partial evaluation of :not
    (is (= :deny (auth/static-eval [:not [:role :admin]] {:roles #{:admin}})))
    (is (= :allow (auth/static-eval [:not [:role :admin]] {:roles #{:user}})))
    (is (= :dynamic (auth/static-eval [:not [:self :id]] {:user-id "u1"})))

    ;; Static vs dynamic :=
    (is (= :allow (auth/static-eval [:= :ctx/plan "pro"] {:ctx/plan "pro"})))
    (is (= :deny (auth/static-eval [:= :ctx/plan "pro"] {:ctx/plan "free"})))
    (is (= :dynamic (auth/static-eval [:= :tenant-id :ctx/tenant-id] {:ctx/tenant-id "t1"})))

    ;; 1-arity static :fn vs 2-arity dynamic :fn
    (is (= :allow (auth/static-eval [:fn (fn [ctx] (:ok? ctx))] {:ok? true})))
    (is (= :deny (auth/static-eval [:fn (fn [ctx] (:ok? ctx))] {:ok? false})))
    (is (= :dynamic (auth/static-eval [:fn (fn [ctx rec] (= (:id ctx) (:id rec)))] {:id 1})))

    ;; Named policy resolution
    (let [policies {:admin-or-self [:or [:role :admin] [:self :id]]}]
      (is (= :allow (auth/static-eval :admin-or-self {:roles #{:admin}} policies)))
      (is (= :dynamic (auth/static-eval :admin-or-self {:roles #{:member}} policies))))))


(deftest eval-record-test
  (testing "evaluates predicates at runtime against ctx and record"
    (is (true? (auth/eval-record :allow {} {})))
    (is (false? (auth/eval-record :deny {} {})))

    ;; :self supports :user-id and :ctx/user-id and fails closed when unauthenticated
    (is (true? (auth/eval-record [:self :id] {:user-id "u1"} {:id "u1"})))
    (is (true? (auth/eval-record [:self :owner-id] {:ctx/user-id "u1"} {:owner-id "u1"})))
    (is (false? (auth/eval-record [:self :id] {:user-id "u1"} {:id "u2"})))
    (is (false? (auth/eval-record [:self :id] {} {:id nil})))

    ;; := compares record fields, ctx keys, and literals
    (is (true? (auth/eval-record [:= :tenant-id :ctx/tenant-id]
                                 {:ctx/tenant-id "t1"}
                                 {:tenant-id "t1"})))
    (is (true? (auth/eval-record [:= :tenant-id :ctx/tenant-id]
                                 {:tenant-id "t1"}
                                 {:tenant-id "t1"})))
    (is (false? (auth/eval-record [:= :tenant-id :ctx/tenant-id]
                                  {:ctx/tenant-id "t1"}
                                  {:tenant-id "t2"})))
    (is (true? (auth/eval-record [:= :status "published"] {} {:status "published"})))

    ;; Combinators and named policies
    (let [policies {:can-view [:or [:role :admin]
                               [:and [:self :owner-id] [:= :tenant-id :ctx/tenant-id]]]}]
      (is (true? (auth/eval-record :can-view {:roles #{:admin}} {:owner-id "u2" :tenant-id "t2"} policies)))
      (is (true? (auth/eval-record :can-view {:user-id "u1" :ctx/tenant-id "t1"} {:owner-id "u1" :tenant-id "t1"} policies)))
      (is (false? (auth/eval-record :can-view {:user-id "u1" :ctx/tenant-id "t1"} {:owner-id "u1" :tenant-id "t2"} policies))))

    ;; :fn 1-arity and 2-arity
    (is (true? (auth/eval-record [:fn (fn [ctx] (:flag ctx))] {:flag true} {})))
    (is (true? (auth/eval-record [:fn (fn [ctx rec] (= (:org ctx) (:org rec)))] {:org :a} {:org :a})))
    (is (false? (auth/eval-record [:fn (fn [ctx rec] (= (:org ctx) (:org rec)))] {:org :a} {:org :b})))))


(deftest required-fields-test
  (testing "extracts all record field keywords referenced by a rule"
    (is (= #{} (auth/required-fields :allow)))
    (is (= #{} (auth/required-fields [:role :admin])))
    (is (= #{:id} (auth/required-fields [:self :id])))
    (is (= #{:tenant-id} (auth/required-fields [:= :tenant-id :ctx/tenant-id])))
    (is (= #{:a :b} (auth/required-fields [:= :a :b])))
    (is (= #{:owner-id :tenant-id}
           (auth/required-fields
             [:or [:role :admin]
              [:and [:self :owner-id] [:not [:= :tenant-id :ctx/tenant-id]]]])))
    (let [policies {:p [:or [:self :id] [:= :org-id :ctx/org-id]]}]
      (is (= #{:id :org-id} (auth/required-fields :p policies))))))
