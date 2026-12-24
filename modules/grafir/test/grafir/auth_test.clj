(ns grafir.auth-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.auth :as auth]))


(set! *warn-on-reflection* true)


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
    (is (= [:authenticated] (auth/validate-rule [:authenticated])))
    (is (= [:is-null :deleted-at] (auth/validate-rule [:is-null :deleted-at])))
    (is (= [:in :arg/orgId :ctx/active-org-ids]
           (auth/validate-rule [:in :arg/orgId :ctx/active-org-ids])))
    (let [f (fn [_] true)
          g (fn [_ _] true)]
      (is (= [:ctx-fn f] (auth/validate-rule [:ctx-fn f])))
      (is (= [:record-fn g] (auth/validate-rule [:record-fn g])))))

  (testing "rejects the legacy :fn predicate with a migration message"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\[:ctx-fn f\].*\[:record-fn f\]"
          (auth/validate-rule [:fn (fn [_ _] true)])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer supported"
          (auth/simplify-rule [:fn (fn [_] true)] {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer supported"
          (auth/eval-record [:fn (fn [_] true)] {} {}))))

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
                 [:and] [:or] [:not] [:not :allow :deny] [:fn :not-a-fn]
                 [:ctx-fn :not-a-fn] [:record-fn] [:authenticated :x] [:is-null]
                 [:is-null :ctx/x] [:in :a] [:in :a :b :c] [:self :arg/id]]]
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
      (is (= :dynamic (auth/static-eval rule {:roles #{:admin} :user-id "u1"})))
      (is (= [:self :id] (auth/simplify-rule rule {:roles #{:admin} :user-id "u1"})))
      (is (= :deny (auth/static-eval rule {:roles #{:admin}}))
          "[:self f] without a principal fails closed before any fetch"))

    ;; Partial evaluation of :not
    (is (= :deny (auth/static-eval [:not [:role :admin]] {:roles #{:admin}})))
    (is (= :allow (auth/static-eval [:not [:role :admin]] {:roles #{:user}})))
    (is (= :dynamic (auth/static-eval [:not [:self :id]] {:user-id "u1"})))

    ;; Static vs dynamic :=
    (is (= :allow (auth/static-eval [:= :ctx/plan "pro"] {:ctx/plan "pro"})))
    (is (= :deny (auth/static-eval [:= :ctx/plan "pro"] {:ctx/plan "free"})))
    (is (= :dynamic (auth/static-eval [:= :tenant-id :ctx/tenant-id] {:ctx/tenant-id "t1"})))

    ;; Static :ctx-fn vs dynamic :record-fn (no arity reflection)
    (is (= :allow (auth/static-eval [:ctx-fn (fn [ctx] (:ok? ctx))] {:ok? true})))
    (is (= :deny (auth/static-eval [:ctx-fn (fn [ctx] (:ok? ctx))] {:ok? false})))
    (is (= :dynamic (auth/static-eval [:record-fn (fn [ctx rec] (= (:id ctx) (:id rec)))] {:id 1})))
    (is (= :dynamic (auth/static-eval [:record-fn (fn [& _] true)] {})))

    ;; Named policy resolution
    (let [policies {:admin-or-self [:or [:role :admin] [:self :id]]}]
      (is (= :allow (auth/static-eval :admin-or-self {:roles #{:admin}} policies)))
      (is (= :dynamic (auth/static-eval :admin-or-self {:roles #{:member} :user-id "u1"} policies)))
      (is (= :deny (auth/static-eval :admin-or-self {:roles #{:member}} policies))))))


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

    ;; :ctx-fn and :record-fn
    (is (true? (auth/eval-record [:ctx-fn (fn [ctx] (:flag ctx))] {:flag true} {})))
    (is (true? (auth/eval-record [:record-fn (fn [ctx rec] (= (:org ctx) (:org rec)))] {:org :a} {:org :a})))
    (is (false? (auth/eval-record [:record-fn (fn [ctx rec] (= (:org ctx) (:org rec)))] {:org :a} {:org :b})))))


(deftest fail-closed-nil-equality-test
  (testing ":= never matches nil == nil through a ctx or arg operand"
    (is (= :deny (auth/static-eval [:= :tenant-id :ctx/tenant-id] {})))
    (is (= :deny (auth/static-eval [:= :ctx/tenant-id :tenant-id] {})))
    (is (= :deny (auth/static-eval [:= :ctx/a :ctx/b] {})))
    (is (= :deny (auth/static-eval [:= :owner-id :arg/ownerId] {} nil {})))
    (is (false? (auth/eval-record [:= :tenant-id :ctx/tenant-id] {} {:tenant-id nil})))
    (is (false? (auth/eval-record [:= :ctx/a :ctx/b] {} {})))
    (is (false? (auth/eval-record [:= :owner-id [:arg :ownerId]] {} {:owner-id nil} nil {}))))
  (testing ":is-null expresses intentional NULL checks"
    (is (= :dynamic (auth/static-eval [:is-null :deleted-at] {})))
    (is (true? (auth/eval-record [:is-null :deleted-at] {} {:deleted-at nil})))
    (is (false? (auth/eval-record [:is-null :deleted-at] {} {:deleted-at "2026-01-01"})))))


(deftest authenticated-test
  (testing ":authenticated checks every supported principal key"
    (is (= :deny (auth/static-eval [:authenticated] {})))
    (is (= :deny (auth/static-eval [:authenticated] {:user-id nil})))
    (doseq [k [:user-id :ctx/user-id :sub :ctx/sub]]
      (is (= :allow (auth/static-eval [:authenticated] {k "p1"})) (str k))
      (is (true? (auth/eval-record [:self :id] {k "p1"} {:id "p1"})) (str k)))))


(deftest in-predicate-test
  (testing "membership over ctx, args, record fields, and literals"
    (is (= :allow (auth/static-eval [:in :arg/orgId :ctx/active-org-ids]
                                    {:active-org-ids #{"o1" "o2"}} nil {:orgId "o1"})))
    (is (= :allow (auth/static-eval [:in [:arg :orgId] :ctx/active-org-ids]
                                    {:ctx/active-org-ids ["o1"]} nil {:orgId "o1"})))
    (is (= :deny (auth/static-eval [:in :arg/orgId :ctx/active-org-ids]
                                   {:active-org-ids #{"o2"}} nil {:orgId "o1"})))
    (is (= :allow (auth/static-eval [:in :ctx/plan #{"pro" "team"}] {:plan "pro"})))
    (is (= :dynamic (auth/static-eval [:in :org-id :ctx/org-ids] {:org-ids #{"o1"}})))
    (is (true? (auth/eval-record [:in :org-id :ctx/org-ids] {:org-ids #{"o1"}} {:org-id "o1"})))
    (is (false? (auth/eval-record [:in :org-id :ctx/org-ids] {:org-ids #{"o1"}} {:org-id "o2"})))
    (is (true? (auth/eval-record [:in :ctx/user-id :member-ids] {:user-id "u1"} {:member-ids ["u1"]}))))
  (testing "fails closed on nil lhs or nil, empty, or non-collection rhs"
    (is (= :deny (auth/static-eval [:in :arg/orgId :ctx/active-org-ids] {:active-org-ids #{"o1"}} nil {})))
    (is (= :deny (auth/static-eval [:in :org-id :ctx/org-ids] {})))
    (is (= :deny (auth/static-eval [:in :org-id :ctx/org-ids] {:org-ids #{}})))
    (is (= :deny (auth/static-eval [:in :org-id :ctx/org-ids] {:org-ids "o1"})))
    (is (= :deny (auth/static-eval [:in :ctx/x #{nil}] {})))
    (is (false? (auth/eval-record [:in :org-id :ctx/org-ids] {:org-ids #{nil}} {:org-id nil})))
    (is (false? (auth/eval-record [:in :ctx/user-id :member-ids] {:user-id "u1"} {:member-ids nil})))))


(deftest uuid-string-normalization-test
  (testing "UUID record values compare equal to principal strings"
    (let [u (java.util.UUID/fromString "00000000-0000-0000-0000-000000000001")
          s (str u)]
      (is (true? (auth/eval-record [:self :id] {:sub s} {:id u})))
      (is (true? (auth/eval-record [:= :owner-id :ctx/sub] {:sub s} {:owner-id u})))
      (is (true? (auth/eval-record [:in :org-id :ctx/org-ids] {:org-ids #{s}} {:org-id u})))
      (is (= :allow (auth/static-eval [:= :ctx/sub u] {:sub s}))))))


(deftest required-fields-test
  (testing "extracts all record field keywords referenced by a rule"
    (is (= #{} (auth/required-fields :allow)))
    (is (= #{} (auth/required-fields [:role :admin])))
    (is (= #{:id} (auth/required-fields [:self :id])))
    (is (= #{:tenant-id} (auth/required-fields [:= :tenant-id :ctx/tenant-id])))
    (is (= #{:a :b} (auth/required-fields [:= :a :b])))
    (is (= #{:deleted-at} (auth/required-fields [:is-null :deleted-at])))
    (is (= #{:org-id} (auth/required-fields [:in :org-id :ctx/org-ids])))
    (is (= #{} (auth/required-fields [:in :arg/orgId [:arg :ids]])))
    (is (= #{:owner-id} (auth/required-fields [:= :owner-id :arg/x])))
    (is (= #{:owner-id :tenant-id}
           (auth/required-fields
             [:or [:role :admin]
              [:and [:self :owner-id] [:not [:= :tenant-id :ctx/tenant-id]]]])))
    (let [policies {:p [:or [:self :id] [:= :org-id :ctx/org-id]]}]
      (is (= #{:id :org-id} (auth/required-fields :p policies))))))
