(ns grafir.plan-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(def ^:private test-schema
  (schema/compile-schema
    {:default-list-max 50
     :policies {:is-admin [:role :admin]}
     :types {:Post {:kind :object
                    :fields {:id {:type [:non-null :ID]}
                             :title {:type [:non-null :String]}}}
             :User {:kind :object
                    :fields {:id {:type [:non-null :ID]}
                             :name {:type [:non-null :String]}
                             :email {:type :String
                                     :auth [:or :is-admin [:self :id]]
                                     :on-deny :mask}
                             :posts {:type [:list :Post]
                                     :max 20
                                     :args {:limit {:type :Int}}
                                     :batch-resolve (fn [_ _ parents]
                                                      (zipmap parents (repeat [])))}}}
             :Query {:fields {:users {:type [:list :User]
                                      :max 10
                                      :args {:limit {:type :Int}}
                                      :resolve (fn [_ _ _] [])}
                              :secret {:type :String
                                       :auth :is-admin
                                       :resolve (fn [_ _ _] "top-secret")}}}
             :Mutation {:fields {:deleteUser {:type :Boolean
                                              :auth :is-admin
                                              :args {:id {:type [:non-null :ID]}}
                                              :resolve (fn [_ _ _] true)}}}}}))


(deftest explain-pure-and-deterministic-test
  (testing "produces deterministic pure EDN Plan IR with cost bound and depth"
    (let [q "query ListUsers($lim: Int) { users(limit: $lim) { id name posts(limit: 5) { id title } } }"
          p1 (plan/explain test-schema q {:variables {"lim" 4} :ctx {:roles #{:user}}})
          p2 (plan/explain test-schema q {:variables {"lim" 4} :ctx {:roles #{:user}}})]
      (is (= p1 p2))
      (is (= 1 (:plan/version p1)))
      (is (= {:type :query :name "ListUsers"} (:plan/operation p1)))
      (is (= 3 (:plan/depth p1)))
      (is (= :allowed (get-in p1 [:plan/auth :status])))
      (is (= 2 (count (:plan/steps p1))))
      ;; Cost bound counts one item node per list element:
      ;; posts = 1 + 5 * (item(1) + id(1) + title(1)) = 16
      ;; users = 1 + 4 * (item(1) + id(1) + name(1) + posts(16)) = 77
      ;; root(1) + users = 78
      (is (= 78 (:plan/cost-bound p1))))))


(deftest cost-bound-upper-bounds-shaped-nodes-test
  (testing "scalar list items are counted so the bound covers every shaped node"
    (let [s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Query {:fields {:tags {:type [:list :String]
                                               :max 3
                                               :resolve (fn [_ _ _] ["a" "b" "c"])}
                                        :grid {:type [:list [:list :Int]]
                                               :max 2
                                               :resolve (fn [_ _ _] [[1 2] [3 4]])}}}}})]
      ;; Shaped nodes: root(1) + tags(1) + 3 items = 5
      (is (= 5 (:plan/cost-bound (plan/explain s "{ tags }"))))
      ;; Shaped nodes: root(1) + grid(1) + 2 rows + 4 cells = 8
      (is (= 8 (:plan/cost-bound (plan/explain s "{ grid }")))))))


(deftest static-auth-denial-emits-zero-steps-test
  (testing "statically denied nullable root query field emits no step but keeps allowed siblings"
    (let [p (plan/explain test-schema "{ secret }" {:ctx {:roles #{:user}}})]
      (is (= :partial (get-in p [:plan/auth :status])))
      (is (= [] (:plan/steps p))))
    (let [p (plan/explain test-schema "{ secret users { id } }" {:ctx {:roles #{:user}}})]
      (is (= :partial (get-in p [:plan/auth :status])))
      (is (= [:users] (mapv :step/field (:plan/steps p))))))

  (testing "statically denied Non-Null root query field denies the whole operation"
    (let [s (schema/compile-schema
              {:policies {:is-admin [:role :admin]}
               :types {:Query {:fields {:ok {:type :String :resolve (fn [_ _ _] "ok")}
                                        :must {:type [:non-null :String]
                                               :auth :is-admin
                                               :resolve (fn [_ _ _] "x")}}}}})
          p (plan/explain s "{ ok must }" {:ctx {}})]
      (is (= :denied (get-in p [:plan/auth :status])))
      (is (= [] (:plan/steps p)))))

  (testing "statically denied root mutation emits zero steps"
    (let [p (plan/explain test-schema "mutation { deleteUser(id: \"1\") }" {:ctx {:roles #{:user}}})]
      (is (= :denied (get-in p [:plan/auth :status])))
      (is (= [] (:plan/steps p)))))

  (testing "authorized root mutation emits mutation step"
    (let [p (plan/explain test-schema "mutation { deleteUser(id: \"1\") }" {:ctx {:roles #{:admin}}})]
      (is (= :allowed (get-in p [:plan/auth :status])))
      (is (= 1 (count (:plan/steps p))))
      (is (= :mutation (:step/kind (first (:plan/steps p))))))))


(deftest requires-injection-and-skip-include-test
  (testing "injects :requires (:id) as internal field when :email is selected without :id"
    (let [p (plan/explain test-schema "{ users { email } }" {:ctx {:user-id "1"}})
          user-children (get-in p [:plan/shape :fields 0 :children])
          id-field (first (filter #(= :id (:field-name %)) user-children))]
      (is (some? id-field))
      (is (true? (:internal? id-field)))))

  (testing "evaluates @skip and @include directives at plan time"
    (let [q "query($inc: Boolean!, $sk: Boolean!) {
               users {
                 id
                 name @include(if: $inc)
                 email @skip(if: $sk)
               }
             }"
          p (plan/explain test-schema q {:variables {"inc" false "sk" true}
                                         :ctx {:roles #{:admin}}})
          user-children (get-in p [:plan/shape :fields 0 :children])]
      (is (= [:id] (mapv :field-name user-children))))))


(deftest max-cost-limit-test
  (testing "rejects queries exceeding :max-cost"
    (let [q "{ users { id posts { id title } } }"]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo
            #"exceeds maximum allowed cost"
            (plan/explain test-schema q {:max-cost 50}))))))


(deftest trusted-documents-store-test
  (testing "indexes documents by ID and SHA-256 hash and rejects unknown documents"
    (let [q "{ users(limit: 2) { id name } }"
          store (plan/trusted-store test-schema {:list-users q})
          by-id (plan/resolve-trusted store :list-users)
          by-str (plan/resolve-trusted store "list-users")
          by-hash (plan/resolve-trusted store (plan/sha256-hex q))]
      (is (= by-id by-str by-hash))
      (is (= 1 (:plan/version (plan/explain test-schema by-id))))
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo
            #"Untrusted GraphQL document"
            (plan/resolve-trusted store "unknown-id")))))

  (testing "rejects invalid documents at store creation time"
    (is (thrown? clojure.lang.ExceptionInfo
          (plan/trusted-store test-schema {:bad "{ nonexistent }"})))))
