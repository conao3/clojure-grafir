(ns grafir.auth-three-valued-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.auth :as auth]))


(deftest negation-keeps-fail-closed-denials-test
  (testing "[:not p] never grants when p failed closed on a missing principal"
    (is (false? (auth/eval-record [:not [:self :owner]] {} {:owner "u1"})))
    (is (= :deny (auth/static-eval [:not [:self :owner]] {})))
    (is (true? (auth/eval-record [:not [:self :owner]] {:user-id "u2"} {:owner "u1"})))
    (is (false? (auth/eval-record [:not [:self :owner]] {:user-id "u1"} {:owner "u1"}))))
  (testing "[:not p] never grants when p failed closed on a nil ctx or arg operand"
    (is (= :deny (auth/static-eval [:not [:= :tenant :ctx/tenant]] {})))
    (is (false? (auth/eval-record [:not [:= :tenant :ctx/tenant]] {} {:tenant "t1"})))
    (is (= :deny (auth/static-eval [:not [:= :owner :arg/owner]] {} nil {})))
    (is (= :deny (auth/static-eval [:not [:in :org :ctx/blocked]] {})))
    (is (= :deny (auth/static-eval [:not [:in :org :ctx/blocked]] {:blocked "o1"}))))
  (testing "[:not p] never grants when p compared a nil record value"
    (is (false? (auth/eval-record [:not [:self :owner]] {:user-id "u1"} {:owner nil})))
    (is (false? (auth/eval-record [:not [:= :tenant :ctx/tenant]] {:tenant "t1"} {:tenant nil})))
    (is (false? (auth/eval-record [:not [:in :org :ctx/blocked]] {:blocked #{"o1"}} {:org nil}))))
  (testing "a definite denial still negates into a grant"
    (is (= :allow (auth/static-eval [:not [:authenticated]] {})))
    (is (= :allow (auth/static-eval [:not [:role :banned]] {:roles #{:member}})))
    (is (true? (auth/eval-record [:not [:in :org :ctx/blocked]] {:blocked #{}} {:org "o1"})))
    (is (true? (auth/eval-record [:not [:in :org :ctx/blocked]] {:blocked #{"o2"}} {:org "o1"}))))
  (testing "combinators follow SQL three-valued logic"
    (is (= :allow (auth/static-eval [:not [:and [:role :banned] [:self :owner]]] {}))
        "FALSE AND unknown is FALSE")
    (is (= :deny (auth/static-eval [:not [:or [:role :banned] [:self :owner]]] {}))
        "FALSE OR unknown is unknown")
    (is (= :allow (auth/static-eval [:or [:role :admin] [:not [:self :owner]]] {:roles #{:admin}})))
    (is (= :missing (auth/eval-record-outcome [:not [:self :owner]] {} {:owner "u1"})))
    (is (= :deny (auth/eval-record-outcome [:self :owner] {:user-id "u2"} {:owner "u1"})))))


(deftest residual-rules-keep-missing-test
  (testing "a residual under [:not] keeps a failed-closed comparison"
    (let [rule [:not [:or [:= :tenant :ctx/tenant] [:is-null :deleted]]]
          residual (auth/simplify-rule rule {})]
      (is (= [:not [:or [:missing] [:is-null :deleted]]] residual))
      (is (false? (auth/eval-record residual {} {:tenant "t1" :deleted "2026-01-01"})))
      (is (false? (auth/eval-record residual {} {:tenant "t1" :deleted nil})))))
  (testing "outside [:not] a failed-closed comparison folds into a denial"
    (is (= :deny (auth/simplify-rule [:and [:is-null :deleted] [:self :owner]] {})))
    (is (= [:is-null :deleted] (auth/simplify-rule [:or [:is-null :deleted] [:self :owner]] {})))))


(deftest nil-operand-test
  (testing "[:= a b] over two nil record fields fails closed"
    (is (false? (auth/eval-record [:= :a :b] {} {:a nil :b nil})))
    (is (false? (auth/eval-record [:not [:= :a :b]] {} {:a nil :b nil})))
    (is (true? (auth/eval-record [:= :a :b] {} {:a 1 :b 1}))))
  (testing "a literal nil operand is an intentional NULL check"
    (is (true? (auth/eval-record [:= :a nil] {} {:a nil})))
    (is (false? (auth/eval-record [:= :a nil] {} {:a 1})))
    (is (true? (auth/eval-record [:not [:= :a nil]] {} {:a 1})))))


(deftest blank-principal-test
  (testing "a blank string principal counts as absent"
    (is (nil? (auth/ctx-user-id {:user-id "  "})))
    (is (= "u1" (auth/ctx-user-id {:user-id "" :sub "u1"})))
    (is (= :deny (auth/static-eval [:authenticated] {:user-id ""})))
    (is (false? (auth/eval-record [:self :owner] {:user-id " "} {:owner " "})))))


(deftest in-operand-validation-test
  (testing "a literal right operand of :in must be a non-empty collection"
    (doseq [rule [[:in :org "o1"] [:in :org nil] [:in :org #{}] [:in :org []] [:in :org 3]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"right operand of :in"
            (auth/validate-rule rule))
          (pr-str rule))))
  (testing "references and non-empty literal collections are accepted"
    (doseq [rule [[:in :org #{"o1"}] [:in :org ["o1" "o2"]] [:in :org :ctx/orgs]
                  [:in :org [:arg :orgs]] [:in :ctx/user-id :members]]]
      (is (= rule (auth/validate-rule rule))))))


;; ---------------------------------------------------------------------------
;; Properties
;; ---------------------------------------------------------------------------

(def ^:private gen-value
  (gen/elements [nil "a" "b"]))


(def ^:private gen-atom
  (gen/one-of
    [(gen/elements [:allow :deny [:authenticated] [:role :admin] [:self :owner]
                    [:is-null :owner] [:= :owner :ctx/tenant] [:= :owner :other]
                    [:= :owner nil] [:= :ctx/tenant "a"] [:= :ctx/tenant :ctx/other]
                    [:in :owner :ctx/orgs] [:in :ctx/tenant :ctx/orgs]
                    [:in :owner #{"a"}] [:in :ctx/tenant :members]])]))


(def ^:private gen-rule
  (gen/recursive-gen
    (fn [inner]
      (gen/one-of
        [(gen/fmap (fn [p] [:not p]) inner)
         (gen/fmap (fn [ps] (into [:and] ps)) (gen/vector inner 1 3))
         (gen/fmap (fn [ps] (into [:or] ps)) (gen/vector inner 1 3))]))
    gen-atom))


(def ^:private gen-ctx
  (gen/let [user gen-value
            tenant gen-value
            other gen-value
            admin? gen/boolean
            orgs (gen/elements [nil #{} #{"a"} ["a" "b"] "a"])]
    (cond-> {:tenant tenant :other other :orgs orgs}
      (some? user) (assoc :user-id user)
      admin? (assoc :roles #{:admin}))))


(def ^:private gen-record
  (gen/let [owner gen-value
            other gen-value
            members (gen/elements [nil [] ["a"] ["b"]])]
    {:owner owner :other other :members members}))


(defspec simplified-rule-agrees-with-full-evaluation 300
  (prop/for-all [rule gen-rule
                 ctx gen-ctx
                 record gen-record]
                (= (auth/eval-record rule ctx record)
                   (auth/eval-record (auth/simplify-rule rule ctx) ctx record))))


(defspec negation-grants-only-after-a-definite-denial 300
  (prop/for-all [rule gen-rule
                 ctx gen-ctx
                 record gen-record]
                (let [outcome (auth/eval-record-outcome rule ctx record)
                      negated (auth/eval-record-outcome [:not rule] ctx record)]
                  (= negated (case outcome
                               :allow :deny
                               :deny :allow
                               :missing :missing)))))


(defspec static-decision-is-sound-for-every-record 300
  (prop/for-all [rule gen-rule
                 ctx gen-ctx
                 record gen-record]
                (case (auth/static-eval rule ctx)
                  :allow (true? (auth/eval-record rule ctx record))
                  :deny (false? (auth/eval-record rule ctx record))
                  :dynamic true)))
