(ns grafir.exec-hardening-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.adapter :as adapter]
    [grafir.deadline :as deadline]
    [grafir.exec :as exec]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(set! *warn-on-reflection* true)


(defn- error-at
  [res path]
  (first (filter #(= path (:path %)) (:errors res))))


;; ---------------------------------------------------------------------------
;; Root static denial and authorization error codes
;; ---------------------------------------------------------------------------

(def ^:private auth-schema
  (schema/compile-schema
    {:policies {:is-admin [:role :admin]}
     :types {:User {:kind :object
                    :fields {:id {:type [:non-null :ID]}
                             :note {:type :String
                                    :auth [:self :id]}}}
             :Query {:fields {:secret {:type :String
                                       :auth :is-admin
                                       :resolve (fn [_ _ _] "top-secret")}
                              :coded {:type :String
                                      :auth :is-admin
                                      :deny-code "ADMIN_ONLY"
                                      :resolve (fn [_ _ _] "x")}
                              :ok {:type [:non-null :String]
                                   :resolve (fn [_ _ _] "ok")}
                              :must {:type [:non-null :String]
                                     :auth :is-admin
                                     :resolve (fn [_ _ _] "must")}
                              :users {:type [:list :User]
                                      :resolve (fn [_ _ _]
                                                 [{:id "u1" :note "mine"}
                                                  {:id "u2" :note "theirs"}])}}}}}))


(deftest root-static-deny-preserves-siblings-test
  (testing "a denied nullable root field does not corrupt Non-Null siblings"
    (let [res (exec/execute auth-schema "{ secret ok }" {:ctx {}})]
      (is (= {:secret nil :ok "ok"} (:data res)))
      (is (= 1 (count (:errors res))))
      (is (= {:code "UNAUTHENTICATED"} (:extensions (error-at res ["secret"]))))))

  (testing "authenticated principals get FORBIDDEN, and :deny-code overrides it"
    (let [res (exec/execute auth-schema "{ secret coded ok }" {:ctx {:user-id "u1"}})]
      (is (= {:secret nil :coded nil :ok "ok"} (:data res)))
      (is (= {:code "FORBIDDEN"} (:extensions (error-at res ["secret"]))))
      (is (= {:code "ADMIN_ONLY"} (:extensions (error-at res ["coded"]))))))

  (testing "a denied Non-Null root field nulls the data with exactly one error"
    (let [res (exec/execute auth-schema "{ ok must }" {:ctx {:user-id "u1"}})]
      (is (nil? (:data res)))
      (is (= [{:message "Not authorized" :path ["must"] :extensions {:code "FORBIDDEN"}}]
             (:errors res)))))

  (testing "runtime shaper denials carry extensions.code"
    (let [res (exec/execute auth-schema "{ users { id note } }" {:ctx {:user-id "u1"}})]
      (is (= [{:id "u1" :note "mine"} {:id "u2" :note nil}] (get-in res [:data :users])))
      (is (= {:code "FORBIDDEN"} (:extensions (error-at res ["users" 1 "note"])))))))


(deftest mutation-static-deny-runs-no-side-effects-test
  (let [calls (atom [])
        s (schema/compile-schema
            {:policies {:is-admin [:role :admin]}
             :types {:Query {:fields {:ok {:type :String :resolve (fn [_ _ _] "ok")}}}
                     :Mutation {:fields {:touch {:type :Boolean
                                                 :auth :allow
                                                 :resolve (fn [_ _ _] (swap! calls conj :touch) true)}
                                         :nuke {:type :Boolean
                                                :auth :is-admin
                                                :resolve (fn [_ _ _] (swap! calls conj :nuke) true)}}}}})]
    (testing "one denied root mutation field executes zero mutations"
      (let [res (exec/execute s "mutation { touch nuke }" {:ctx {}})]
        (is (= [] @calls))
        (is (nil? (:data res)))
        (is (= [{:message "Not authorized" :path ["nuke"] :extensions {:code "UNAUTHENTICATED"}}]
               (:errors res)))))
    (testing "allowed mutations run serially"
      (let [res (exec/execute s "mutation { touch nuke }" {:ctx {:roles #{:admin}}})]
        (is (= {:touch true :nuke true} (:data res)))
        (is (= [:touch :nuke] @calls))))))


(deftest renamed-mutation-type-test
  (testing "fail-closed and planning use the configured :mutation-type"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires explicit :auth"
          (schema/compile-schema
            {:mutation-type :Commands
             :types {:Query {:fields {:ok {:type :String}}}
                     :Commands {:fields {:run {:type :Boolean
                                               :resolve (fn [_ _ _] true)}}}}})))))


(deftest strict-auth-mode-test
  (testing ":strict requires explicit :auth on every root Query field"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Strict authorization: field Query.ok"
          (schema/compile-schema
            {:auth-mode :strict
             :types {:Query {:fields {:ok {:type :String}}}}})))
    (is (some? (schema/compile-schema
                 {:auth-mode :strict
                  :types {:Query {:fields {:ok {:type :String :auth :allow}}}}})))))


;; ---------------------------------------------------------------------------
;; Argument-based authorization
;; ---------------------------------------------------------------------------

(deftest arg-based-auth-test
  (let [calls (atom 0)
        s (schema/compile-schema
            {:types {:Query {:fields {:ok {:type :String :resolve (fn [_ _ _] "ok")}}}
                     :Mutation {:fields {:archiveOrg {:type :Boolean
                                                      :args {:orgId {:type [:non-null :ID]}}
                                                      :auth [:in :arg/orgId :ctx/active-org-ids]
                                                      :resolve (fn [_ _ _] (swap! calls inc) true)}}}}})
        q "mutation($o: ID!) { archiveOrg(orgId: $o) }"
        ctx {:user-id "u1" :active-org-ids #{"o1"}}]
    (testing "explain evaluates arg-based rules statically"
      (is (= :allowed (get-in (plan/explain s q {:variables {"o" "o1"} :ctx ctx}) [:plan/auth :status])))
      (is (= :denied (get-in (plan/explain s q {:variables {"o" "o2"} :ctx ctx}) [:plan/auth :status]))))
    (testing "execute enforces the same decision"
      (is (= {:data {:archiveOrg true}} (exec/execute s q {:variables {"o" "o1"} :ctx ctx})))
      (is (nil? (:data (exec/execute s q {:variables {"o" "o2"} :ctx ctx}))))
      (is (= 1 @calls)))))


;; ---------------------------------------------------------------------------
;; Batch loader integrity and list limits
;; ---------------------------------------------------------------------------

(defn- batch-schema
  [batch-fn]
  (schema/compile-schema
    {:auth-mode :permissive
     :types {:User {:kind :object
                    :fields {:id {:type [:non-null :ID]}
                             :score {:type :Int :batch-resolve batch-fn}}}
             :Query {:fields {:users {:type [:list :User]
                                      :resolve (fn [_ _ _] [{:id "1"} {:id "2"}])}}}}}))


(deftest batch-resolve-count-mismatch-test
  (testing "a sequential result with the wrong count fails closed instead of broadcasting"
    (let [seen (atom [])
          s (batch-schema (fn [_ _ _] [42]))
          res (exec/execute s "{ users { id score } }" {:on-error #(swap! seen conj %)})]
      (is (= [{:id "1" :score nil} {:id "2" :score nil}] (get-in res [:data :users])))
      (is (= {:code "INTERNAL_SERVER_ERROR"} (:extensions (error-at res ["users" 0 "score"]))))
      (is (= 1 (count @seen)) "one failed batch step is reported once")
      (is (= :execute (:phase (first @seen))))))
  (testing "nil gives every parent nil, and matching results zip by parent"
    (is (= [{:id "1" :score nil} {:id "2" :score nil}]
           (get-in (exec/execute (batch-schema (fn [_ _ _] nil)) "{ users { id score } }") [:data :users])))
    (is (= [{:id "1" :score 1} {:id "2" :score 2}]
           (get-in (exec/execute (batch-schema (fn [_ _ ps] (mapv #(parse-long (:id %)) ps)))
                                 "{ users { id score } }")
                   [:data :users])))))


(deftest list-max-runtime-enforcement-test
  (let [s (schema/compile-schema
            {:auth-mode :permissive
             :types {:Query {:fields {:tags {:type [:list :String]
                                             :max 3
                                             :resolve (fn [_ _ _] ["a" "b" "c" "d"])}
                                      :few {:type [:list :String]
                                            :max 3
                                            :resolve (fn [_ _ _] ["a"])}}}}})
        res (exec/execute s "{ tags few }")]
    (is (= {:tags nil :few ["a"]} (:data res)))
    (is (= "LIST_LIMIT_EXCEEDED" (get-in (error-at res ["tags"]) [:extensions :code])))))


;; ---------------------------------------------------------------------------
;; Plan / ctx safety
;; ---------------------------------------------------------------------------

(deftest plan-ctx-guard-test
  (let [admin-plan (plan/explain auth-schema "{ secret }" {:ctx {:roles #{:admin}}})]
    (testing "a plan executes unchanged for the ctx it was planned for"
      (is (= {:data {:secret "top-secret"}}
             (exec/execute auth-schema admin-plan {:ctx {:roles #{:admin}}}))))
    (testing "a different ctx re-plans instead of reusing the admin decision"
      (let [res (exec/execute auth-schema admin-plan {:ctx {:user-id "u9"}})]
        (is (= {:secret nil} (:data res)))
        (is (= "FORBIDDEN" (get-in (error-at res ["secret"]) [:extensions :code])))))
    (testing "a plan stripped of its metadata is rejected even for the same ctx"
      (let [res (exec/execute auth-schema (into {} admin-plan) {:ctx {:roles #{:admin}}})]
        (is (= "PLAN_CTX_MISMATCH" (get-in res [:errors 0 :extensions :code])))))
    (testing "a plan without a recorded source is rejected for a different ctx"
      (let [res (exec/execute auth-schema
                              (vary-meta admin-plan dissoc :grafir/source)
                              {:ctx {:user-id "u9"}})]
        (is (= "PLAN_CTX_MISMATCH" (get-in res [:errors 0 :extensions :code])))))))


;; ---------------------------------------------------------------------------
;; :wrap-mutation and observability
;; ---------------------------------------------------------------------------

(deftest wrap-mutation-test
  (let [log (atom [])
        s (schema/compile-schema
            {:types {:Result {:kind :object
                              :fields {:ok {:type :Boolean}
                                       :detail {:type :String
                                                :resolve (fn [ctx _ _]
                                                           (if (:fail-detail? ctx)
                                                             (throw (RuntimeException. "boom"))
                                                             (str "tx=" (:tx ctx))))}}}
                     :Query {:fields {:ok {:type :String :resolve (fn [_ _ _] "ok")}}}
                     :Mutation {:fields {:save {:type :Result
                                                :auth :allow
                                                :resolve (fn [ctx _ _]
                                                           (swap! log conj [:save (:tx ctx)])
                                                           {:ok true})}}}}})
        wrap (fn [_ctx field-info thunk]
               (swap! log conj [:begin (:field field-info)])
               (try
                 (let [v (thunk {:tx :t1})]
                   (swap! log conj [:commit])
                   v)
                 (catch Exception e
                   (swap! log conj [:rollback])
                   (throw e))))]
    (testing "commits and passes ctx overrides to the resolver and selection set"
      (let [res (exec/execute s "mutation { save { ok detail } }" {:wrap-mutation wrap})]
        (is (= {:data {:save {:ok true :detail "tx=:t1"}}} res))
        (is (= [[:begin :save] [:save :t1] [:commit]] @log))))
    (testing "an error in the post-mutation selection set rolls back and nulls the field"
      (reset! log [])
      (let [res (exec/execute s "mutation { save { ok detail } }"
                              {:wrap-mutation wrap :ctx {:fail-detail? true}})]
        (is (= {:save nil} (:data res)))
        (is (= ["save" "detail"] (:path (first (:errors res)))))
        (is (= [[:begin :save] [:save :t1] [:rollback]] @log))))))


(deftest wrap-mutation-rolls-back-on-shaped-errors-test
  (let [log (atom [])
        s (schema/compile-schema
            {:types {:Result {:kind :object
                              :fields {:ok {:type :Boolean}
                                       :owner {:type :String :auth [:role :admin]}
                                       :must {:type [:non-null :String]}}}
                     :Query {:fields {:ok {:type :String :resolve (fn [_ _ _] "ok")}}}
                     :Mutation {:fields {:save {:type :Result
                                                :auth :allow
                                                :resolve (fn [_ _ _] {:ok true :owner "x" :must nil})}}}}})
        wrap (fn [_ _ thunk]
               (try
                 (let [v (thunk)]
                   (swap! log conj :commit)
                   v)
                 (catch Exception e
                   (swap! log conj :rollback)
                   (throw e))))]
    (testing "a statically denied field in the selection set rolls back"
      (reset! log [])
      (let [res (exec/execute s "mutation { save { ok owner } }" {:wrap-mutation wrap})]
        (is (= [:rollback] @log))
        (is (= {:save nil} (:data res)))
        (is (= [["save" "owner"]] (mapv :path (:errors res))))
        (is (= "UNAUTHENTICATED" (get-in res [:errors 0 :extensions :code])))))
    (testing "a Non-Null null in the selection set rolls back"
      (reset! log [])
      (let [res (exec/execute s "mutation { save { ok must } }" {:wrap-mutation wrap})]
        (is (= [["save" "must"]] (mapv :path (:errors res)))))
      (is (= [:rollback] @log)))
    (testing "a clean selection set commits"
      (reset! log [])
      (is (= {:data {:save {:ok true}}}
             (exec/execute s "mutation { save { ok } }" {:wrap-mutation wrap})))
      (is (= [:commit] @log)))
    (testing "a wrapper that never calls its thunk yields an error, not a silent null"
      (let [res (exec/execute s "mutation { save { ok } }" {:wrap-mutation (fn [_ _ _] nil)})]
        (is (= {:save nil} (:data res)))
        (is (= "INTERNAL_SERVER_ERROR" (get-in res [:errors 0 :extensions :code])))))))


(deftest masked-mutation-static-deny-reports-error-test
  (let [s (schema/compile-schema
            {:types {:Query {:fields {:ok {:type :String}}}
                     :Mutation {:fields {:hush {:type :Boolean
                                                :auth [:role :admin]
                                                :on-deny :mask
                                                :resolve (fn [_ _ _] true)}}}}})
        res (exec/execute s "mutation { hush }" {:ctx {:user-id "u1"}})]
    (is (nil? (:data res)))
    (is (= [{:message "Not authorized" :path ["hush"] :extensions {:code "FORBIDDEN"}}]
           (:errors res)))))


(deftest introspection-respects-derived-list-max-test
  (testing "introspection lists are bounded by the schema, not :default-list-max"
    (let [s (schema/compile-schema
              {:auth-mode :permissive
               :default-list-max 5
               :types {:Query {:fields {:a {:type :String}}}}})
          q "{ __schema { types { name fields { name } enumValues { name } } directives { locations } } }"
          res (exec/execute s q)]
      (is (nil? (:errors res)))
      (is (< 5 (count (get-in res [:data :__schema :types]))))
      (is (seq (mapcat :locations (get-in res [:data :__schema :directives])))))))


(deftest on-event-error-flag-test
  (let [events (atom [])
        s (schema/compile-schema
            {:auth-mode :permissive
             :types {:Query {:fields {:boom {:type :String
                                             :resolve (fn [_ _ _] (throw (RuntimeException. "x")))}}}}})]
    (exec/execute s "{ boom }" {:on-event #(swap! events conj %)})
    (is (true? (:error? (first (filter #(= :step (:event %)) @events)))))))


;; ---------------------------------------------------------------------------
;; Adapter contract without :pg/* coupling
;; ---------------------------------------------------------------------------

(def ^:private store
  {:orgs [{:id "o1" :name "Acme"} {:id "o2" :name "Globex"}]
   :teams {"o1" [{:id "t1" :name "Core" :org-id "o1"} {:id "t2" :name "Ops" :org-id "o1"}]
           "o2" [{:id "t3" :name "R&D" :org-id "o2"}]}
   :members {"t1" [{:id "m1" :name "Ann"}]
             "t2" []
             "t3" [{:id "m2" :name "Bo"} {:id "m3" :name "Cy"}]}})


(defrecord MemoryAdapter
  [calls]

  adapter/DataSourceAdapter

  (compile-type [_ _ _ _] nil)


  (compile-field
    [_ _ _ field-def _]
    (select-keys field-def [:mem/collection]))


  (validate-plan-field [_ _ _ _] :ok)


  (plan-step
    [_ step-ctx]
    {:step/id (:step/id step-ctx)
     :step/level (:step/level step-ctx)
     :step/depends-on (:step/depends-on step-ctx)
     :step/kind (if (= :child (:kind step-ctx)) :mem/batch-get :mem/scan)
     :mem/collection (get-in step-ctx [:field-def :adapter-meta :mem/collection])
     :mem/columns (mapv :field-name (:selection step-ctx))})


  (execute-step
    [_ exec-ctx step parent-rows]
    (swap! calls conj {:kind (:step/kind step)
                       :parents (count parent-rows)
                       :timeout-ms (:timeout-ms exec-ctx)})
    (let [coll (get store (:mem/collection step))]
      (if (:step/batch? step)
        (into {} (map (fn [p] [(:id p) (get coll (:id p) [])])) parent-rows)
        coll))))


(deftest custom-adapter-without-pg-coupling-test
  (let [calls (atom [])
        s (schema/compile-schema
            {:auth-mode :permissive
             :adapters {:mem (->MemoryAdapter calls)}
             :types {:Member {:kind :object
                              :fields {:id {:type [:non-null :ID]}
                                       :name {:type :String}}}
                     :Team {:kind :object
                            :adapter :mem
                            :fields {:id {:type [:non-null :ID]}
                                     :name {:type :String}
                                     :members {:type [:list :Member]
                                               :mem/collection :members}}}
                     :Org {:kind :object
                           :adapter :mem
                           :fields {:id {:type [:non-null :ID]}
                                    :name {:type :String}
                                    :teams {:type [:list :Team]
                                            :mem/collection :teams}}}
                     :Query {:fields {:orgs {:type [:list :Org]
                                             :adapter :mem
                                             :mem/collection :orgs}}}}})
        q "{ orgs { name teams { name members { name } } } }"
        p (plan/explain s q)]
    (testing "plans root and child batch steps through the generic contract"
      (is (= [:mem/scan :mem/batch-get :mem/batch-get] (mapv :step/kind (:plan/steps p))))
      (is (= [false true true] (mapv :step/batch? (:plan/steps p))))
      (is (= [nil :id :id] (mapv :step/batch-parent-key (:plan/steps p))))
      (is (empty? (filter #(= "pg" (namespace %)) (mapcat keys (:plan/steps p))))))
    (testing "executes one adapter call per level and shapes the nested result"
      (let [res (exec/execute s q {:timeout-ms 60000})]
        (is (= {:data {:orgs [{:name "Acme" :teams [{:name "Core" :members [{:name "Ann"}]}
                                                    {:name "Ops" :members []}]}
                              {:name "Globex" :teams [{:name "R&D" :members [{:name "Bo"} {:name "Cy"}]}]}]}}
               res))
        (is (= [{:kind :mem/scan :parents 1}
                {:kind :mem/batch-get :parents 2}
                {:kind :mem/batch-get :parents 3}]
               (mapv #(dissoc % :timeout-ms) @calls)))
        (testing "adapters receive the remaining request budget"
          (is (every? #(<= 0 (:timeout-ms %) 60000) @calls)))))))


(defrecord HookedAdapter
  [calls wraps call-thunk?]

  adapter/DataSourceAdapter

  (compile-type [_ _ _ _] nil)


  (compile-field
    [_ _ _ field-def _]
    (select-keys field-def [:mem/collection :mem/key]))


  (validate-plan-field [_ _ _ _] :ok)


  (plan-step
    [_ step-ctx]
    {:step/id (:step/id step-ctx)
     :step/level (:step/level step-ctx)
     :step/depends-on (:step/depends-on step-ctx)
     :step/kind (if (= :child (:kind step-ctx)) :mem/batch-get :mem/scan)
     :mem/collection (get-in step-ctx [:field-def :adapter-meta :mem/collection])})


  (execute-step
    [_ exec-ctx step parent-rows]
    (swap! calls conj (:mem/snapshot exec-ctx))
    (let [coll (get store (:mem/collection step))]
      (if (:step/batch? step)
        (into {} (map (fn [p] [(:id p) (get coll (:id p) [])])) parent-rows)
        coll)))


  adapter/FieldValueAdapter

  (read-field-value
    [_ {:keys [field-name field-def]} parent-val]
    (if-let [k (get-in field-def [:adapter-meta :mem/key])]
      (some-> (get parent-val k) str/upper-case)
      (get parent-val field-name)))


  adapter/OperationAdapter

  (wrap-operation
    [_ _ op-info thunk]
    (swap! wraps conj op-info)
    (when call-thunk?
      (thunk {:mem/snapshot 42}))))


(defn- hooked-schema
  [a]
  (schema/compile-schema
    {:auth-mode :permissive
     :adapters {:mem a}
     :types {:Team {:kind :object
                    :adapter :mem
                    :fields {:id {:type [:non-null :ID]}
                             :label {:type :String :mem/key :name}}}
             :Org {:kind :object
                   :adapter :mem
                   :fields {:id {:type [:non-null :ID]}
                            :name {:type :String}
                            :teams {:type [:list :Team]
                                    :mem/collection :teams}}}
             :Query {:fields {:orgs {:type [:list :Org]
                                     :adapter :mem
                                     :mem/collection :orgs}}}
             :Mutation {:fields {:touch {:type :String
                                         :resolve (fn [_ _ _] "ok")}}}}}))


(deftest optional-execution-adapter-hooks-test
  (testing "FieldValueAdapter reads plain fields and OperationAdapter overrides reach every step"
    (let [calls (atom [])
          wraps (atom [])
          s (hooked-schema (->HookedAdapter calls wraps true))
          res (exec/execute s "{ orgs { name teams { label } } }")]
      (is (= {:data {:orgs [{:name "Acme" :teams [{:label "CORE"} {:label "OPS"}]}
                            {:name "Globex" :teams [{:label "R&D"}]}]}}
             res))
      (is (= [{:operation :query :step-count 2}] @wraps))
      (is (= [42 42] @calls))))

  (testing "mutations are never wrapped as read operations"
    (let [wraps (atom [])
          s (hooked-schema (->HookedAdapter (atom []) wraps true))]
      (is (= {:data {:touch "ok"}} (exec/execute s "mutation { touch }")))
      (is (empty? @wraps))))

  (testing "a wrapper that never calls its thunk fails the operation with a masked error"
    (let [errors (atom [])
          s (hooked-schema (->HookedAdapter (atom []) (atom []) false))
          res (exec/execute s "{ orgs { name } }" {:on-error #(swap! errors conj %)})]
      (is (nil? (:data res)))
      (is (= "Internal server error" (get-in res [:errors 0 :message])))
      (is (= 1 (count @errors))))))


(deftest precompiled-plan-budget-test
  (let [calls (atom 0)
        s (schema/compile-schema
            {:types {:Query {:fields {:n {:type :Int
                                          :resolve (fn [_ _ _] (swap! calls inc))}}}}})
        p (plan/explain s "{ n }")]
    (doseq [ctx [{} {:user-id "other"}]]
      (let [res (exec/execute s p {:ctx ctx :max-cost 1})]
        (is (= "COST_LIMIT_EXCEEDED" (get-in res [:errors 0 :extensions :code])))
        (is (not (contains? res :data)))))
    (is (zero? @calls))
    (is (= {:data {:n 1}} (exec/execute s p {:max-cost (:plan/cost-bound p)})))))


(deftest serial-mutation-propagation-test
  (let [calls (atom [])
        save (fn [_ _ _] (swap! calls conj :save) {:ok true :must nil})
        s (schema/compile-schema
            {:types {:Query {:fields {:ok {:type :Boolean :resolve (constantly true)}}}
                     :Result {:fields {:ok {:type :Boolean}
                                       :must {:type [:non-null :String]}
                                       :extra {:type :String :resolve (fn [_ _ _] (throw (Exception.)))}}}
                     :Mutation {:fields {:save {:type [:non-null :Result] :auth :allow :resolve save}
                                         :optional {:type :Result :auth :allow :resolve save}}}}})
        wrapped {:wrap-mutation (fn [_ _ thunk] (thunk))}]
    (doseq [opts [{} wrapped]]
      (reset! calls [])
      (let [res (exec/execute s "mutation { a: save { ok } b: save { x: must } c: save { ok } }" opts)]
        (is (= [:save :save] @calls))
        (is (= [["b" "x"]] (mapv :path (:errors res))))
        (is (nil? (:data res))))
      (reset! calls [])
      (let [res (exec/execute s "mutation { a: optional { must } b: save { ok } }" opts)]
        (is (= [:save :save] @calls))
        (is (= {:a nil :b {:ok true}} (:data res)))))
    (testing "a nullable child error cancels the next write only if the wrapper rolls back the Non-Null root"
      (let [q "mutation { a: save { extra } b: save { ok } }"]
        (reset! calls [])
        (is (= {:a {:extra nil} :b {:ok true}} (:data (exec/execute s q))))
        (is (= [:save :save] @calls))
        (reset! calls [])
        (let [res (exec/execute s q wrapped)]
          (is (= [["a" "extra"]] (mapv :path (:errors res))))
          (is (nil? (:data res)))
          (is (= [:save] @calls)))))))


(deftest cancellation-and-wrapped-mutation-timeout-test
  (testing "InterruptedException in a blocking resolver aborts execution with CANCELLED and preserves interrupt flag"
    (let [started (promise)
          second-calls (atom 0)
          s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Query {:fields {:first {:type :String
                                                :resolve (fn [_ _ _]
                                                           (deliver started true)
                                                           (Thread/sleep 5000)
                                                           "one")}
                                        :second {:type :String
                                                 :resolve (fn [_ _ _]
                                                            (swap! second-calls inc)
                                                            "two")}}}}})
          outcome (promise)
          worker (Thread.
                   (fn []
                     (let [res (exec/execute s "{ first second }")]
                       (deliver outcome {:res res
                                         :interrupted? (.isInterrupted (Thread/currentThread))}))))]
      (.start worker)
      (is (true? (deref started 2000 false)))
      (.interrupt worker)
      (.join worker 2000)
      (let [{:keys [res interrupted?]} (deref outcome 100 nil)]
        (is (nil? (:data res)))
        (is (= "CANCELLED" (get-in res [:errors 0 :extensions :code])))
        (is (zero? @second-calls))
        (is (true? interrupted?)))))

  (testing ":wrap-mutation does not downgrade TIMEOUT or CANCELLED to field null-node or run subsequent mutations"
    (let [calls (atom [])
          started (atom nil)
          s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Payload {:fields {:ok {:type :Boolean}}}
                       :Query {:fields {:ok {:type :Boolean :resolve (constantly true)}}}
                       :Mutation {:fields {:first {:type :Payload
                                                   :resolve (fn [_ _ _]
                                                              (swap! calls conj :first)
                                                              (reset! started (System/nanoTime))
                                                              (Thread/sleep 80)
                                                              {:ok true})}
                                           :second {:type :Payload
                                                    :resolve (fn [_ _ _]
                                                               (swap! calls conj :second)
                                                               {:ok true})}}}}})
          ;; Timeout fires in post-mutation selection set inside wrap-mutation thunk:
          ;; must abort the entire request with {:data nil}, not {:data {:first nil}}.
          ;; Exclude planning and scheduling delays before the first resolver.
          now (fn [] (if-let [t @started] (- (System/nanoTime) t) 0))
          timeout-res (with-redefs [deadline/now-ns now]
                        (exec/execute s
                                      "mutation { first { ok } second { ok } }"
                                      {:timeout-ms 25
                                       :wrap-mutation (fn [_ _ thunk] (thunk))}))]
      (is (= [:first] @calls))
      (is (nil? (:data timeout-res)))
      (is (= "TIMEOUT" (get-in timeout-res [:errors 0 :extensions :code])))
      (is (nil? (get-in timeout-res [:errors 0 :path]))))

    ;; Cancellation flag set during :first resolver (without throwing InterruptedException)
    ;; is consumed by check-deadline! in post-mutation selection set inside wrap-mutation:
    ;; must abort immediately and NEVER execute :second.
    (let [calls (atom [])
          s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Payload {:fields {:ok {:type :Boolean}}}
                       :Query {:fields {:ok {:type :Boolean :resolve (constantly true)}}}
                       :Mutation {:fields {:first {:type :Payload
                                                   :resolve (fn [_ _ _]
                                                              (swap! calls conj :first)
                                                              (.interrupt (Thread/currentThread))
                                                              {:ok true})}
                                           :second {:type :Payload
                                                    :resolve (fn [_ _ _]
                                                               (swap! calls conj :second)
                                                               {:ok true})}}}}})
          outcome (promise)
          worker (Thread.
                   (fn []
                     (deliver outcome
                              (exec/execute s
                                            "mutation { first { ok } second { ok } }"
                                            {:wrap-mutation (fn [_ _ thunk] (thunk))}))))]
      (.start worker)
      (.join worker 2000)
      (let [res (deref outcome 100 nil)]
        (is (nil? (:data res)))
        (is (= "CANCELLED" (get-in res [:errors 0 :extensions :code])))
        (is (= [:first] @calls))))))


(deftest non-exception-throwable-boundary-test
  (testing "AssertionError and StackOverflowError in resolvers are masked and reported to :on-error"
    (let [seen (atom [])
          recurse (fn recurse
                    [n]
                    (if (zero? n) "done" (str (recurse (dec n)))))
          s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Query {:fields {:ok {:type :String :resolve (constantly "fine")}
                                        :badAssert {:type :String
                                                    :resolve (fn [_ _ _]
                                                               (assert false "invariant broken"))}
                                        :badStack {:type :String
                                                   :resolve (fn [_ _ _]
                                                              (recurse 100000))}}}}})
          res (exec/execute s "{ ok badAssert badStack }" {:on-error #(swap! seen conj %)})]
      (is (= {:ok "fine" :badAssert nil :badStack nil} (:data res)))
      (is (= 2 (count (:errors res))))
      (is (= #{["badAssert"] ["badStack"]} (into #{} (map :path) (:errors res))))
      (is (every? #(= "INTERNAL_SERVER_ERROR" (get-in % [:extensions :code])) (:errors res)))
      (is (= 2 (count @seen)))
      (is (some #(instance? AssertionError (:throwable %)) @seen))
      (is (some #(instance? StackOverflowError (:throwable %)) @seen)))))


(deftest execution-boundaries-and-reliability-test
  (testing "FB-04: exceptions thrown by :on-event do not break query or committed mutation execution"
    (let [writes (atom 0)
          s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Query {:fields {:hello {:type :String :resolve (constantly "world")}}}
                       :Mutation {:fields {:save {:type :String
                                                  :resolve (fn [_ _ _]
                                                             (swap! writes inc)
                                                             "saved")}}}}})
          bad-hook (fn [_] (throw (RuntimeException. "telemetry sink down")))]
      (is (= {:data {:hello "world"}}
             (exec/execute s "{ hello }" {:on-event bad-hook})))
      (is (= {:data {:save "saved"}}
             (exec/execute s "mutation { save }" {:on-event bad-hook})))
      (is (= 1 @writes))))

  (testing "FB-05: multiple aliases of the same step-less property report distinct error paths"
    (let [s (schema/compile-schema
              {:auth-mode :permissive
               :types {:User {:fields {:tags {:type [:list :String] :max 2}}}
                       :Query {:fields {:u {:type :User
                                            :resolve (constantly {:tags ["x" "y" "z"]})}}}}})
          res (exec/execute s "{ u { a: tags b: tags } }")]
      (is (= {:u {:a nil :b nil}} (:data res)))
      (is (= 2 (count (:errors res))))
      (is (= #{["u" "a"] ["u" "b"]} (into #{} (map :path) (:errors res))))))

  (testing "FB-06 & FB-07: invalid or throwing :resolve-type and non-sequential list values report to :on-error and isolate failure"
    (let [errors-seen (atom [])
          s (schema/compile-schema
              {:auth-mode :permissive
               :types {:A {:kind :object :fields {:a {:type :String}}}
                       :B {:kind :object :fields {:b {:type :String}}}
                       :C {:kind :object :fields {:c {:type :String}}}
                       :Item {:kind :union
                              :members [:A :B]
                              :resolve-type (fn [_ v]
                                              (case (:mode v)
                                                :throw (throw (RuntimeException. "type resolver exploded"))
                                                :wrong :C
                                                :nil nil
                                                :ok :A))}
                       :Query {:fields {:good {:type :Item :resolve (constantly {:mode :ok :a "ok"})}
                                        :wrongType {:type :Item :resolve (constantly {:mode :wrong :c "nope"})}
                                        :throwingType {:type :Item :resolve (constantly {:mode :throw})}
                                        :unresolvedType {:type :Item :resolve (constantly {:mode :nil})}
                                        :badList {:type [:list :Int] :resolve (constantly #{1 2})}}}}})
          res (exec/execute s
                            "{ good { ... on A { a } } wrongType { __typename } throwingType { __typename } unresolvedType { __typename } badList }"
                            {:on-error #(swap! errors-seen conj %)})]
      (is (= {:good {:a "ok"}
              :wrongType nil
              :throwingType nil
              :unresolvedType nil
              :badList nil}
             (:data res)))
      (is (= #{["wrongType"] ["throwingType"] ["unresolvedType"] ["badList"]}
             (into #{} (map :path) (:errors res))))
      (is (= #{["wrongType"] ["throwingType"] ["unresolvedType"] ["badList"]}
             (into #{} (map :path) @errors-seen)))))

  (testing "FB-08: extreme or malformed :timeout-ms values never leak raw ArithmeticException or ClassCastException"
    (let [s (schema/compile-schema
              {:auth-mode :permissive
               :types {:Query {:fields {:hello {:type :String :resolve (constantly "world")}}}}})]
      (is (= {:data {:hello "world"}}
             (exec/execute s "{ hello }" {:timeout-ms Long/MAX_VALUE})))
      (is (= {:data {:hello "world"}}
             (exec/execute s "{ hello }" {:timeout-ms Double/POSITIVE_INFINITY})))
      (is (= "TIMEOUT"
             (get-in (exec/execute s "{ hello }" {:timeout-ms Double/NEGATIVE_INFINITY})
                     [:errors 0 :extensions :code])))
      (doseq [invalid ["not-a-number" Double/NaN]]
        (let [bad-res (exec/execute s "{ hello }" {:timeout-ms invalid})]
          (is (seq (:errors bad-res)))
          (is (= "INTERNAL_SERVER_ERROR" (get-in bad-res [:errors 0 :extensions :code]))))))))


(def ^:private nested-grid-cell-gen
  (gen/frequency [[7 (gen/fmap (fn [n] {:id n :name (str "User-" n)}) (gen/elements ["u1" "u2" "u3"]))]
                  [1 (gen/return {:id "u-bad" :name nil})]
                  [1 (gen/return nil)]]))


(def ^:private nested-grid-row-gen
  (gen/frequency [[8 (gen/vector nested-grid-cell-gen 0 4)]
                  [1 (gen/return nil)]]))


(defspec nested-list-non-null-bubbling-and-list-max-prop 60
  (let [box (atom [])
        s (schema/compile-schema
            {:auth-mode :permissive
             :types {:User {:fields {:id {:type [:non-null :ID]}
                                     :name {:type [:non-null :String]}}}
                     :Query {:fields {:ok {:type [:non-null :String]
                                           :resolve (fn [_ _ _] "ok")}
                                      :grid {:type [:list [:non-null [:list [:non-null :User]]]]
                                             :max 3
                                             :resolve (fn [_ _ _] @box)}
                                      :strictGrid {:type [:non-null [:list [:non-null [:list [:non-null :User]]]]]
                                                   :max 3
                                                   :resolve (fn [_ _ _] @box)}}}}})]
    (prop/for-all [matrix (gen/vector nested-grid-row-gen 0 5)]
                  (reset! box matrix)
                  (let [over-max? (or (> (count matrix) 3)
                                      (boolean (some #(and (sequential? %) (> (count %) 3)) matrix)))
                        has-null-violation? (boolean
                                              (some (fn [row]
                                                      (or (nil? row)
                                                          (some (fn [u] (or (nil? u) (nil? (:name u)))) row)))
                                                    matrix))
                        nullable-res (exec/execute s "{ ok grid { id name } }")
                        strict-res (exec/execute s "{ ok strictGrid { id name } }")]
                    (cond
                      over-max?
                      (and (= {:ok "ok" :grid nil} (:data nullable-res))
                           (some #(= "LIST_LIMIT_EXCEEDED" (get-in % [:extensions :code])) (:errors nullable-res))
                           (nil? (:data strict-res))
                           (some #(= "LIST_LIMIT_EXCEEDED" (get-in % [:extensions :code])) (:errors strict-res)))

                      has-null-violation?
                      (and (= {:ok "ok" :grid nil} (:data nullable-res))
                           (seq (:errors nullable-res))
                           (nil? (:data strict-res))
                           (seq (:errors strict-res)))

                      :else
                      (and (nil? (:errors nullable-res))
                           (= {:ok "ok" :grid matrix} (:data nullable-res))
                           (nil? (:errors strict-res))
                           (= {:ok "ok" :strictGrid matrix} (:data strict-res))))))))
