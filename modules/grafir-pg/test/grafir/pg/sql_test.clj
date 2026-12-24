(ns grafir.pg.sql-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.adapter :as adapter]
    [grafir.pg.core :as pg]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.sql.authz :as sql-authz]
    [grafir.pg.sql.cursor :as sql-cursor]
    [grafir.pg.sql.filter :as sql-filter]
    [grafir.pg.types :as types]
    [grafir.schema.core :as schema])
  (:import
    (java.util
      UUID)))


(set! *warn-on-reflection* true)


(deftest compile-root-select-test
  (testing "parameterized root select with filters, sort, limit cap, and offset"
    (let [u1 (UUID/fromString "11111111-2222-3333-4444-555555555555")
          [q & params]
          (pg/compile-root-select
            {:table :users
             :pk :id
             :pk-type :uuid
             :columns [{:field :id :column :id :pg-type :uuid}
                       {:field :name :column :name :pg-type :text}]
             :row-authz [:= :tenant_id :ctx/tenant-id]
             :ctx {:ctx/tenant-id "acme"}
             :filters-spec {:name_search {:column :name :op :ilike :pg-type :text}
                            :id_in {:column :id :op :in :pg-type :uuid}}
             :filter {:name_search "%alice%"
                      :id_in [u1]}
             :sorts-spec {:name {:column :name :pg-type :text}}
             :sort {:by :name :dir :desc}
             :limit 500
             :field-max 25
             :offset 10})]
      (is (str/includes? q "SELECT \"_t\".\"id\" AS \"id\", \"_t\".\"name\" AS \"name\" FROM \"users\" AS \"_t\""))
      (is (str/includes? q "WHERE \"_t\".\"tenant_id\" = ? AND \"_t\".\"id\" IN (?) AND \"_t\".\"name\" ILIKE ?"))
      (is (str/includes? q "ORDER BY \"_t\".\"name\" DESC NULLS LAST, \"_t\".\"id\" ASC"))
      (is (str/includes? q "LIMIT ? OFFSET ?"))
      ;; Never interpolates user values into SQL text
      (is (not (str/includes? q "acme")))
      (is (not (str/includes? q "alice")))
      ;; Respects min(requested-limit, field-max)
      (is (= ["acme" u1 "%alice%" 25 10] params)))))


(deftest compile-child-batch-select-test
  (testing "one-to-many LATERAL per-parent Top-N query offline"
    (let [[q & params]
          (pg/compile-child-batch-select
            {:table :posts
             :pk :id
             :pk-type :uuid
             :fk :author_id
             :parent-key-type :uuid
             :columns [{:field :id :column :id :pg-type :uuid}
                       {:field :title :column :title :pg-type :text}]
             :sorts-spec {:created_at {:column :created_at :pg-type :timestamptz}}
             :sort {:by :created_at :dir :desc}
             :limit 50
             :field-max 10})]
      (is (str/includes? q "SELECT \"_p\".\"_k\" AS \"_grafir_parent_key\", \"_c\".*"))
      (is (str/includes? q "FROM unnest(?::uuid[]) WITH ORDINALITY AS \"_p\"(\"_k\", \"_ord\")"))
      (is (str/includes? q "CROSS JOIN LATERAL ("))
      (is (str/includes? q "WHERE \"_t\".\"author_id\" = \"_p\".\"_k\""))
      (is (str/includes? q "ORDER BY \"_t\".\"created_at\" DESC NULLS LAST, \"_t\".\"id\" ASC"))
      (is (str/includes? q "LIMIT ?"))
      (is (str/ends-with? q "ORDER BY \"_p\".\"_ord\""))
      (is (= [:$parent-keys 10] params))))

  (testing "many-to-many join-table LATERAL query"
    (let [p1 (UUID/fromString "11111111-1111-1111-1111-111111111111")
          [q & params]
          (pg/compile-child-batch-select
            {:table :tags
             :pk :id
             :pk-type :uuid
             :join {:through :post_tags
                    :parent-col :post_id
                    :child-col :tag_id
                    :child-pk :id}
             :parent-key-type :uuid
             :parent-keys [p1]
             :columns [{:field :id :column :id :pg-type :uuid}
                       {:field :name :column :name :pg-type :text}]
             :field-max 5})]
      (is (str/includes? q "FROM \"post_tags\" AS \"_j\" INNER JOIN \"tags\" AS \"_t\" ON \"_t\".\"id\" = \"_j\".\"tag_id\""))
      (is (str/includes? q "WHERE \"_j\".\"post_id\" = \"_p\".\"_k\""))
      (is (types/pg-array? (first params)))
      (is (= [p1] (:values (first params))))
      (is (= 5 (second params)))))

  (testing "to-one cardinality caps per-parent limit to 1"
    (let [[_ & params]
          (pg/compile-child-batch-select
            {:table :users
             :pk :id
             :fk :id
             :parent-key-type :uuid
             :columns [:id :name]
             :cardinality :one
             :limit 100
             :field-max 100})]
      (is (= [:$parent-keys 1] params)))))


(deftest child-connection-shares-matching-cursor-projection-test
  (let [pg-adapter (pg/adapter)
        spec {:kind :child
              :connection? true
              :table :posts
              :pk :id
              :pk-type :uuid
              :fk :author_id
              :parent-key-type :uuid
              :columns [:title]
              :limit 2}
        plan #(adapter/plan-step pg-adapter (merge spec %))
        step (plan {})
        [q & params] (:pg/sql step)]
    (is (str/includes? q "\"_t\".\"id\" AS \"_grafir_cursor_v\""))
    (is (= 1 (count (re-seq #"AS \"_grafir_cursor_" q))))
    (is (= [:$parent-keys 3] params))
    (is (= {:_grafir_cursor_v :uuid} (:pg/field-types step)))
    (is (true? (get-in step [:pg/connection :shared-cursor-column?])))
    (doseq [[column pg-type] [[:created_at :timestamptz] [:id :text]]]
      (let [step (plan {:sorts-spec {:custom {:column column :pg-type pg-type}}
                        :sort :custom})
            q (first (:pg/sql step))]
        (is (= 2 (count (re-seq #"AS \"_grafir_cursor_" q))))
        (is (= {:_grafir_cursor_v pg-type :_grafir_cursor_pk :uuid}
               (:pg/field-types step)))
        (is (nil? (get-in step [:pg/connection :shared-cursor-column?])))))))


(deftest child-connection-shapes-each-typed-key-once-test
  (let [pg-adapter (pg/adapter)
        pk (UUID/fromString "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        alias (str/upper-case (str pk))
        step (adapter/plan-step pg-adapter
                                {:kind :child
                                 :connection? true
                                 :table :posts
                                 :fk :author_id
                                 :parent-key-type :uuid
                                 :pk-type :uuid
                                 :columns [:title]
                                 :limit 1})
        statements (atom [])
        cursors (atom [])
        encode sql-cursor/encode-cursor
        parents (mapv #(hash-map :id %) [alias pk "invalid" nil alias])]
    (with-redefs [pg-exec/execute-sql (fn [_ [_ key-param & _] _]
                                        (swap! statements conj (:values key-param))
                                        [{:_grafir_parent_key pk :_grafir_cursor_v pk :title "First"}])
                  sql-cursor/encode-cursor (fn [cursor]
                                             (swap! cursors conj cursor)
                                             (encode cursor))]
      (let [grouped (adapter/execute-step pg-adapter {} step parents)]
        (is (= [[pk]] @statements))
        (is (= [{:v pk :pk pk}] @cursors))
        (is (= (get grouped alias) (get grouped pk)))
        (is (= [] (get-in grouped ["invalid" :edges])))
        (is (not (contains? grouped nil)))))))


(deftest auth-predicate-and-silent-masking-test
  (let [u1 (UUID/fromString "11111111-1111-1111-1111-111111111111")]
    (testing "static :role folds to TRUE/FALSE before SQL generation"
      (is (= {:sql "TRUE" :params []}
             (sql-authz/compile-auth-pred [:or [:role :admin] [:self :id]]
                                          {:roles #{:admin} :user-id u1}
                                          {:table-alias :_t :col-types {:id :uuid}})))
      (is (= {:sql "\"_t\".\"id\" = ?" :params [u1]}
             (sql-authz/compile-auth-pred [:or [:role :admin] [:self :id]]
                                          {:roles #{:member} :user-id u1}
                                          {:table-alias :_t :col-types {:id :uuid}})))
      (is (= {:sql "FALSE" :params []}
             (sql-authz/compile-auth-pred [:self :id]
                                          {:roles #{:member}}
                                          {:table-alias :_t :col-types {:id :uuid}}))))

    (testing "silent :mask compiles to CASE WHEN ... THEN col ELSE NULL END"
      (let [[q & params]
            (pg/compile-root-select
              {:table :users
               :pk :id
               :pk-type :uuid
               :columns [{:field :id :column :id :pg-type :uuid}
                         {:field :email :column :email :pg-type :text
                          :auth [:or [:role :admin] [:self :id]]
                          :on-deny :mask}]
               :ctx {:roles #{:member} :user-id u1}
               :field-max 10})]
        (is (str/includes? q "CASE WHEN \"_t\".\"id\" = ? THEN \"_t\".\"email\" ELSE NULL END AS \"email\""))
        (is (= [u1 10] params))))

    (testing ":record-fn predicate cannot be compiled to SQL and fails closed"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be compiled to SQL"
            (sql-authz/compile-auth-pred [:record-fn (fn [_ctx _rec] true)] {} {:table-alias :_t}))))))


(deftest cursor-pagination-test
  (let [u1 (UUID/fromString "11111111-1111-1111-1111-111111111111")
        cursor (pg/encode-cursor {:v "2026-04-01T00:00:00Z" :pk u1})]
    (is (= {:v "2026-04-01T00:00:00Z" :pk (str u1)}
           (pg/decode-cursor cursor)))
    (let [[q & params]
          (pg/compile-root-select
            {:table :posts
             :pk :id
             :pk-type :uuid
             :columns [{:field :id :column :id :pg-type :uuid}
                       {:field :created_at :column :created_at :pg-type :timestamptz}]
             :sorts-spec {:created_at {:column :created_at :pg-type :timestamptz}}
             :sort {:by :created_at :dir :desc}
             :cursor cursor
             :field-max 10})]
      (is (str/includes? q "(\"_t\".\"created_at\" < ? OR (\"_t\".\"created_at\" = ? AND \"_t\".\"id\" > ?) OR \"_t\".\"created_at\" IS NULL)"))
      (is (= 4 (count params)))
      (is (= u1 (nth params 2)))
      (is (= 10 (nth params 3))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed pagination cursor"
          (pg/decode-cursor "!!!not-base64!!!")))))


(deftest adapter-compile-and-plan-validation-test
  (let [pg-adapter (pg/adapter)]
    (testing "integrates with grafir.schema.core/compile-schema"
      (let [compiled (schema/compile-schema
                       {:adapters {:pg pg-adapter}
                        :types {:Query {:fields {:users {:type [:list :User]
                                                         :adapter :pg
                                                         :pg/table :users
                                                         :pg/filters {:name {:column :name :op :ilike}
                                                                      :email {:column :email :op :=}}
                                                         :pg/sorts {:name {:column :name}
                                                                    :email {:column :email}}
                                                         :pg/pagination #{:offset :cursor}}}}
                                :User {:adapter :pg
                                       :pg/table :users
                                       :pg/pk :id
                                       :pg/pk-type :uuid
                                       :pg/row-authz [:= :tenant_id :ctx/tenant-id]
                                       :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                                                :name {:type [:non-null :String] :pg/type :text}
                                                :email {:type :String
                                                        :pg/type :text
                                                        :auth [:or [:role :admin] [:self :id]]
                                                        :on-deny :mask}}}}})]
        (is (= #{:email} (get-in compiled [:types :User :adapter-meta :pg/masked-fields])))
        (is (= :users (get-in compiled [:types :User :adapter-meta :pg/table])))))

    (testing "rejects :on-deny :mask on Non-Null field at compile time"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot use :on-deny :mask on Non-Null"
            (adapter/compile-field pg-adapter :User :email
                                   {:type [:non-null :String]
                                    :on-deny :mask
                                    :pg/type :text}
                                   {}))))

    (testing "rejects unknown PG type at compile time"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported PostgreSQL type"
            (adapter/compile-field pg-adapter :User :blob
                                   {:type :String
                                    :pg/type :bytea}
                                   {}))))

    (testing "plan-time rejection of filter, sort, and cursor over masked columns"
      (let [field-ir {:adapter-meta {:pg/filters {:email_eq {:column :email :op :=}
                                                  :name_eq {:column :name :op :=}}
                                     :pg/sorts {:email {:column :email}
                                                :name {:column :name}}
                                     :pg/default-sort :email}}
            auth-meta {:masked-fields #{:email}}]
        (is (= :ok (adapter/validate-plan-field pg-adapter field-ir {:filter {:name_eq "Alice"}
                                                                     :sort {:by :name :dir :asc}}
                                                auth-meta)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot filter on masked column"
              (adapter/validate-plan-field pg-adapter field-ir {:filter {:email_eq "a@b.com"}} auth-meta)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot sort on masked column"
              (adapter/validate-plan-field pg-adapter field-ir {:sort {:by :email :dir :asc}} auth-meta)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot use cursor pagination over masked column"
              (adapter/validate-plan-field pg-adapter field-ir {:cursor "abc"} auth-meta)))))

    (testing "offline plan-step returns deterministic EDN plan step with zero DB connection"
      (let [step (adapter/plan-step pg-adapter
                                    {:step/id 1
                                     :step/level 1
                                     :step/depends-on [0]
                                     :kind :child
                                     :table :posts
                                     :pk :id
                                     :pk-type :uuid
                                     :fk :author_id
                                     :parent-key-field :id
                                     :parent-key-type :uuid
                                     :columns [{:field :id :column :id :pg-type :uuid}
                                               {:field :title :column :title :pg-type :text}]
                                     :field-max 5})]
        (is (= :pg/batch-select (:step/kind step)))
        (is (= :pg (:step/adapter step)))
        (is (= {:id :uuid :title :text} (:pg/field-types step)))
        (is (vector? (:pg/sql step)))
        (is (str/includes? (first (:pg/sql step)) "CROSS JOIN LATERAL"))))))


(deftest client-input-limits-test
  (let [spec {:table :users
              :pk :id
              :columns [{:field :id :column :id :pg-type :int8}
                        {:field :name :column :name :pg-type :text}]
              :filters-spec {:ids {:column :id :op :in :pg-type :int8}
                             :name {:column :name :op :ilike :pg-type :text}
                             :q {:columns [:name] :op :ilike-any}}
              :arg-specs {:ids {:column :id :op :in :pg-type [:array :int8]}}
              :field-max 10}
        bad-input (fn [f]
                    (try
                      (f)
                      nil
                      (catch clojure.lang.ExceptionInfo e
                        (when (true? (:grafir/public? (ex-data e)))
                          (get-in (ex-data e) [:extensions :code])))))]
    (testing ":in lists are bounded by :max-in-values (default 1000)"
      (is (some? (pg/compile-root-select (assoc spec :filter {:ids (vec (range 1000))}))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :filter {:ids (vec (range 1001))})))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :max-in-values 2 :filter {:ids [1 2 3]})))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :max-in-values 2 :args {:ids [1 2 3]}))))))
    (testing ":ilike and :ilike-any patterns are bounded in length and wildcards"
      (is (some? (pg/compile-root-select (assoc spec :filter {:name "%al_ce%"}))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :filter {:name (apply str (repeat 257 "a"))})))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :filter {:name (apply str (repeat 11 "%"))})))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :filter {:q "a_b_c_d_e_f_g_h_i_j_k_"})))))
      (is (= "BAD_USER_INPUT"
             (bad-input #(pg/compile-root-select (assoc spec :max-ilike-length 3 :filter {:q "abcd"}))))))
    (testing "adapter and field limits are validated at compile time"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"max-in-values"
            (pg/adapter {:max-in-values 0})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"max-ilike-length"
            (schema/compile-schema
              {:adapters {:pg (pg/adapter {})}
               :auth-mode :permissive
               :types {:User {:kind :object :adapter :pg :pg/table :users
                              :fields {:id {:type [:non-null :ID] :pg/type :int8}}}
                       :Query {:fields {:users {:type [:list :User] :adapter :pg
                                                :pg/max-ilike-length -1}}}}}))))
    (testing "field limits flow into planned SQL"
      (let [s (schema/compile-schema
                {:adapters {:pg (pg/adapter {:max-in-values 5})}
                 :auth-mode :permissive
                 :types {:UserFilter {:kind :input-object :fields {:ids {:type [:list :ID]}}}
                         :User {:kind :object :adapter :pg :pg/table :users
                                :fields {:id {:type [:non-null :ID] :pg/type :int8}}}
                         :Query {:fields {:users {:type [:list :User] :adapter :pg
                                                  :args {:filter {:type :UserFilter}}
                                                  :pg/filters {:ids {:column :id :op :in}}
                                                  :pg/max-in-values 2}
                                          :allUsers {:type [:list :User] :adapter :pg
                                                     :args {:filter {:type :UserFilter}}
                                                     :pg/filters {:ids {:column :id :op :in}}}}}}})
            explain (requiring-resolve 'grafir.plan/explain)]
        (is (= "BAD_USER_INPUT"
               (bad-input #(explain s "{ users(filter: {ids: [1, 2, 3]}) { id } }"))))
        (is (some? (explain s "{ allUsers(filter: {ids: [1, 2, 3]}) { id } }")))
        (is (= "BAD_USER_INPUT"
               (bad-input #(explain s "{ allUsers(filter: {ids: [1, 2, 3, 4, 5, 6]}) { id } }"))))))))


(deftest multi-operator-filter-boolean-and-empty-map-test
  (let [filters-spec {:active {:column :active :ops #{:= :!= :is-null} :pg-type :bool}
                      :deleted_at {:column :deleted_at :ops #{:is-null} :pg-type :timestamptz}}]
    (testing "boolean false values are preserved in :ops maps (keyword and string keys)"
      (is (= [{:sql "\"_t\".\"deleted_at\" IS NOT NULL" :params []}]
             (sql-filter/compile-filters filters-spec {:deleted_at {:is-null false}} :_t {})))
      (is (= [{:sql "\"_t\".\"deleted_at\" IS NOT NULL" :params []}]
             (sql-filter/compile-filters filters-spec {:deleted_at {"is-null" false}} :_t {})))
      (is (= [{:sql "\"_t\".\"deleted_at\" IS NULL" :params []}]
             (sql-filter/compile-filters filters-spec {:deleted_at {:is-null true}} :_t {})))
      (is (= [{:sql "\"_t\".\"active\" = ?" :params [false]}]
             (sql-filter/compile-filters filters-spec {:active {:= false}} :_t {})))
      (is (= [{:sql "\"_t\".\"active\" IS DISTINCT FROM ?" :params [false]}]
             (sql-filter/compile-filters filters-spec {:active {:!= false}} :_t {}))))
    (testing "empty operator map is rejected with BAD_USER_INPUT"
      (try
        (sql-filter/compile-filters filters-spec {:active {}} :_t {})
        (is false "Expected BAD_USER_INPUT for empty operator map")
        (catch clojure.lang.ExceptionInfo e
          (is (= :invalid-filter (:grafir/error (ex-data e))))
          (is (true? (:grafir/public? (ex-data e))))
          (is (= "BAD_USER_INPUT" (get-in (ex-data e) [:extensions :code]))))))))


(deftest cursor-ilike-and-auth-arg-boundary-test
  (let [bad-code (fn [thunk]
                   (try
                     (thunk)
                     nil
                     (catch clojure.lang.ExceptionInfo e
                       (when (:grafir/public? (ex-data e))
                         (get-in (ex-data e) [:extensions :code])))))]
    (testing "FB-53: rejects oversized cursors and non-scalar :pk / :v cursor fields with BAD_USER_INPUT"
      (let [oversized (apply str (repeat 5000 "A"))
            non-scalar-pk (.encodeToString (java.util.Base64/getUrlEncoder)
                                           (.getBytes "{\"pk\":{\"nested\":1}}" java.nio.charset.StandardCharsets/UTF_8))
            non-scalar-v (.encodeToString (java.util.Base64/getUrlEncoder)
                                          (.getBytes "{\"pk\":\"11111111-1111-1111-1111-111111111111\",\"v\":[1,2]}"
                                                     java.nio.charset.StandardCharsets/UTF_8))]
        (is (= "BAD_USER_INPUT" (bad-code #(pg/decode-cursor oversized))))
        (is (= "BAD_USER_INPUT"
               (bad-code #(pg/compile-root-select
                            {:table :posts :pk :id :pk-type :text :columns [:id]
                             :cursor non-scalar-pk}))))
        (is (= "BAD_USER_INPUT"
               (bad-code #(pg/compile-root-select
                            {:table :posts :pk :id :pk-type :uuid
                             :columns [{:field :id :pg-type :uuid} {:field :title :pg-type :text}]
                             :sorts-spec {:title {:column :title :pg-type :text}}
                             :sort {:by :title :dir :asc}
                             :cursor non-scalar-v}))))))

    (testing "FB-56: rejects non-string :ilike values and trailing odd backslashes while allowing even backslashes"
      (let [fspec {:name {:column :name :op :ilike :pg-type :text}
                   :any {:columns [:name :bio] :op :ilike-any}}]
        (is (= "BAD_USER_INPUT" (bad-code #(sql-filter/compile-filters fspec {:name 123} :_t {}))))
        (is (= "BAD_USER_INPUT" (bad-code #(sql-filter/compile-filters fspec {:name "abc\\"} :_t {}))))
        (is (= "BAD_USER_INPUT" (bad-code #(sql-filter/compile-filters fspec {:name "abc\\\\\\"} :_t {}))))
        (is (= "BAD_USER_INPUT" (bad-code #(sql-filter/compile-filters fspec {:any "abc\\"} :_t {:name :text :bio :text}))))
        (is (= [{:sql "\"_t\".\"name\" ILIKE ?" :params ["abc\\\\"]}]
               (sql-filter/compile-filters fspec {:name "abc\\\\"} :_t {})))))

    (testing "FB-56: authorization predicates encode :arg/* operands via encode-user-value (BAD_USER_INPUT on invalid client input)"
      (let [opts {:table-alias :_t
                  :column-map {}
                  :col-types {:org_id :uuid :tags [:array :uuid]}}]
        (is (= "BAD_USER_INPUT"
               (bad-code #(sql-authz/compile-auth-pred [:= :org_id :arg/org] {} (assoc opts :args {:org "not-a-uuid"})))))
        (is (= "BAD_USER_INPUT"
               (bad-code #(sql-authz/compile-auth-pred [:in :org_id :arg/orgs] {} (assoc opts :args {:orgs ["not-a-uuid"]})))))
        (is (= "BAD_USER_INPUT"
               (bad-code #(sql-authz/compile-auth-pred [:in :arg/tag :tags] {} (assoc opts :args {:tag "not-a-uuid"})))))))))


(def ^:private filter-boundary-val-gen
  (gen/elements [false true 0 1 -1 "" "abc" "%a_" nil [] [""] ["x" "y"] [0 1] [nil]]))


(defspec compile-filters-boundary-values-prop 100
  (let [fspec {:active_op {:column :active :op := :pg-type :bool}
               :active_ops {:column :active :ops #{:= :!= :is-null} :pg-type :bool}
               :score_op {:column :score :op := :pg-type :int4}
               :score_ops {:column :score :ops #{:= :!= :< :<= :> :>= :in :is-null} :pg-type :int4}
               :label_op {:column :label :op := :pg-type :text}
               :label_ilike {:column :label :op :ilike :pg-type :text}
               :label_in {:column :label :op :in :pg-type :text}
               :label_null {:column :label :op :is-null :pg-type :text}
               :label_ops {:column :label :ops #{:= :!= :< :<= :> :>= :in :ilike :is-null} :pg-type :text}
               :any_search {:columns [:label :bio] :op :ilike-any}}
        col-types {:active :bool :score :int4 :label :text :bio :text}
        direct-keys [:active_op :score_op :label_op :label_ilike :label_in :label_null :any_search]
        ops-entries [[:active_ops :=] [:active_ops :!=] [:active_ops :is-null]
                     [:score_ops :=] [:score_ops :!=] [:score_ops :<] [:score_ops :<=]
                     [:score_ops :>] [:score_ops :>=] [:score_ops :in] [:score_ops :is-null]
                     [:label_ops :=] [:label_ops :!=] [:label_ops :<] [:label_ops :<=]
                     [:label_ops :>] [:label_ops :>=] [:label_ops :in] [:label_ops :ilike] [:label_ops :is-null]]]
    (prop/for-all [dk (gen/elements direct-keys)
                   dv filter-boundary-val-gen
                   [ok op-kw] (gen/elements ops-entries)
                   ov filter-boundary-val-gen]
                  (let [check-one (fn [filter-map]
                                    (try
                                      (let [clauses (sql-filter/compile-filters fspec filter-map :_t col-types)]
                                        (and (vector? clauses)
                                             (every? (fn [{:keys [sql params]}]
                                                       (and (string? sql)
                                                            (not (str/blank? sql))
                                                            (vector? params)
                                                            (= (count (filter #(= \? %) sql))
                                                               (count params))))
                                                     clauses)))
                                      (catch clojure.lang.ExceptionInfo e
                                        (and (true? (:grafir/public? (ex-data e)))
                                             (= "BAD_USER_INPUT" (get-in (ex-data e) [:extensions :code]))))))]
                    (and (check-one {dk dv})
                         (check-one {ok {op-kw ov}})
                         ;; Falsy scalar values false, 0, "" must never be silently dropped
                         (= 1 (count (sql-filter/compile-filters fspec {:active_op false} :_t col-types)))
                         (= 1 (count (sql-filter/compile-filters fspec {:score_op 0} :_t col-types)))
                         (= 1 (count (sql-filter/compile-filters fspec {:label_op ""} :_t col-types)))
                         (= 1 (count (sql-filter/compile-filters fspec {:label_ilike ""} :_t col-types)))
                         (= 1 (count (sql-filter/compile-filters fspec {:any_search ""} :_t col-types))))))))
