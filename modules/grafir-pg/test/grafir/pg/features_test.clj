(ns grafir.pg.features-test
  "Offline tests for grafir-pg argument mapping, fail-closed compile checks,
   sort normalization, public input errors, full-type column resolution,
   output type alignment, NULL-safe keyset pagination, SQL authorization
   parity, connections, pagination modes, and expanded filters."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter :as adapter]
    [grafir.core :as grafir]
    [grafir.pg.core :as pg]
    [grafir.pg.sql.authz :as sql-authz]
    [grafir.pg.sql.sort :as sql-sort]
    [grafir.pg.types :as types])
  (:import
    (java.time
      Instant
      LocalDate)
    (java.util
      UUID)
    (org.postgresql.util
      PGobject)))


(set! *warn-on-reflection* true)


(def ^:private u1 (UUID/fromString "11111111-1111-1111-1111-111111111111"))
(def ^:private org-a (UUID/fromString "0a000000-0000-0000-0000-000000000001"))
(def ^:private org-b (UUID/fromString "0a000000-0000-0000-0000-000000000002"))


(def ^:private date-time-scalar
  {:parse-literal (fn [node] (Instant/parse (:value node)))
   :parse-value (fn [v] (Instant/parse v))
   :serialize (fn [v] (str "dt:" v))})


(def ^:private json-scalar
  {:parse-literal (fn [node] (:value node))
   :parse-value identity
   :serialize identity})


(defn- schema-def
  []
  {:adapters {:pg (pg/adapter)}
   :scalars {:DateTime date-time-scalar
             :JSON json-scalar}
   :policies {:operator [:role :operator]}
   :types
   {:SortDir {:kind :enum :values [:ASC :DESC]}
    :ArticleSortField {:kind :enum :values [:RATING :VIEW_COUNT :TITLE]}
    :ArticleSort {:kind :input-object
                  :fields {:by {:type [:non-null :ArticleSortField]}
                           :dir {:type :SortDir}}}
    :AuthorFilter {:kind :input-object
                   :fields {:email {:type :String}
                            :search {:type :String}
                            :deleted {:type :Boolean}}}
    :Author {:kind :object
             :adapter :pg
             :pg/table :authors
             :pg/pk :id
             :pg/pk-type :uuid
             :pg/columns {:org_id :uuid :deleted_at {:pg/type :timestamptz}}
             :pg/row-authz [:and [:authenticated] [:in :org_id :ctx/org-ids] [:is-null :deleted_at]]
             :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                      :name {:type [:non-null :String] :pg/type :text}
                      :email {:type :String
                              :pg/type :citext
                              :auth :operator
                              :on-deny :mask}
                      :articles {:type [:non-null [:list [:non-null :Article]]]
                                 :max 10
                                 :pg/fk :author_id
                                 :pg/parent-key :id
                                 :args {:first {:type :Int}}}}}
    :Article {:kind :object
              :adapter :pg
              :pg/table :articles
              :pg/pk :id
              :pg/pk-type :uuid
              :pg/columns {:author_id :uuid}
              :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                       :title {:type [:non-null :String] :pg/type :text}
                       :viewCount {:type [:non-null :String] :pg/column :view_count :pg/type :int8}
                       :rating {:type :Int :pg/type :int4}
                       :createdAt {:type :String :pg/column :created_at :pg/type :timestamptz}
                       :createdAtTyped {:type :DateTime :pg/column :created_at :pg/type :timestamptz}
                       :meta {:type :String :pg/type :jsonb}
                       :metaJson {:type :JSON :pg/column :meta :pg/type :jsonb}
                       :author {:type :Author
                                :pg/fk :id
                                :pg/parent-key :author_id}}}
    :ArticleEdge {:kind :object
                  :fields {:node {:type [:non-null :Article]}
                           :cursor {:type [:non-null :String]}}}
    :PageInfo {:kind :object
               :fields {:hasNextPage {:type [:non-null :Boolean]}
                        :hasPreviousPage {:type [:non-null :Boolean]}
                        :startCursor {:type :String}
                        :endCursor {:type :String}}}
    :ArticleConnection {:kind :object
                        :fields {:edges {:type [:non-null [:list [:non-null :ArticleEdge]]] :max 25}
                                 :pageInfo {:type [:non-null :PageInfo]}}}
    :Query {:kind :object
            :fields {:author {:type :Author
                              :adapter :pg
                              :args {:id {:type [:non-null :ID]}}
                              :pg/args {:id {:column :id}}}
                     :authorByEmail {:type :Author
                                     :adapter :pg
                                     :args {:email {:type :String}}
                                     :pg/args {:email :email}}
                     :authors {:type [:list :Author]
                               :adapter :pg
                               :max 50
                               :args {:limit {:type :Int}
                                      :offset {:type :Int}
                                      :name {:type :String}
                                      :filter {:type :AuthorFilter}
                                      :sort {:type :ArticleSort}}
                               :pg/args {:name {:column :name}}
                               :pg/filters {:email {:column :email :op :=}
                                            :search {:columns [:name :email] :op :ilike-any}
                                            :deleted {:column :deleted_at :op :is-null}}
                               :pg/sorts {:title {:column :name}}
                               :pg/pagination :offset
                               :pg/max-offset 5}
                     :articles {:type [:list :Article]
                                :adapter :pg
                                :max 50
                                :args {:first {:type :Int}
                                       :after {:type :String}
                                       :offset {:type :Int}
                                       :sort {:type :ArticleSort}}
                                :pg/sorts {:rating {:column :rating}
                                           :view_count {:column :view_count}}
                                :pg/pagination :cursor}
                     :articleConnection {:type [:non-null :ArticleConnection]
                                         :adapter :pg
                                         :pg/table :articles
                                         :pg/connection? true
                                         :max 100
                                         :args {:first {:type :Int}
                                                :after {:type :String}
                                                :sort {:type :ArticleSort}}
                                         :pg/sorts {:rating {:column :rating}
                                                    :title {:column :title}}}}}}})


(defn- compiled
  []
  (grafir/compile-schema (schema-def)))


(def ^:private operator-ctx
  {:user-id u1 :roles #{:operator} :org-ids #{org-b org-a}})


(def ^:private member-ctx
  {:user-id u1 :roles #{:member} :org-ids [org-a]})


(defn- step-for
  [plan field]
  (first (filter #(= field (:step/field %)) (:plan/steps plan))))


(deftest pg-args-mapping-test
  (let [s (compiled)]
    (testing "a mapped Non-Null argument compiles into a parameterized WHERE predicate"
      (let [p (grafir/explain s "query($id: ID!) { author(id: $id) { name } }"
                              {:ctx operator-ctx :variables {"id" (str u1)}})
            [q & params] (:pg/sql (step-for p :author))]
        (is (str/includes? q "\"_t\".\"id\" = ?"))
        (is (str/includes? q "LIMIT ?"))
        (is (= u1 (some #(when (uuid? %) %) params)))
        (is (= 1 (last params)))))

    (testing "an omitted optional argument omits its predicate on a list field"
      (let [p (grafir/explain s "{ authors { id } }" {:ctx operator-ctx})
            [q] (:pg/sql (step-for p :authors))]
        (is (not (str/includes? q "\"_t\".\"name\" =")))
        (is (not (str/includes? q "FALSE"))))
      (let [p (grafir/explain s "{ authors(name: \"Al\") { id } }" {:ctx operator-ctx})
            [q] (:pg/sql (step-for p :authors))]
        (is (str/includes? q "\"_t\".\"name\" = ?"))))

    (testing "a to-one lookup with every mapped argument omitted matches nothing"
      (let [p (grafir/explain s "{ authorByEmail { name } }" {:ctx operator-ctx})
            [q] (:pg/sql (step-for p :authorByEmail))]
        (is (str/includes? q "FALSE"))))

    (testing "an optional argument given as null matches nothing (never the first row)"
      (let [p (grafir/explain s "{ authorByEmail(email: null) { name } }" {:ctx operator-ctx})
            [q] (:pg/sql (step-for p :authorByEmail))]
        (is (str/includes? q "FALSE"))))

    (testing "an argument that is neither reserved nor mapped fails schema compilation"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"neither a pagination, filter, or sort argument"
            (grafir/compile-schema
              (assoc-in (schema-def) [:types :Query :fields :author :pg/args] nil))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"maps undeclared argument"
            (grafir/compile-schema
              (assoc-in (schema-def) [:types :Query :fields :author :pg/args] {:slug :slug})))))

    (testing "resolver-backed fields on a :pg type keep their own arguments"
      (is (some? (grafir/compile-schema
                   (assoc-in (schema-def) [:types :Author :fields :greeting]
                             {:type :String
                              :args {:lang {:type :String}}
                              :resolve (fn [_ _ _] "hi")})))))))


(deftest sort-normalization-test
  (testing "GraphQL enum strings, keywords, and case-insensitive directions"
    (doseq [[arg expected] [[{:by "rating" :dir "DESC"} [:rating :desc]]
                            [{:by "RATING" :dir "asc"} [:rating :asc]]
                            [{:by :rating :dir :desc} [:rating :desc]]
                            [{"by" "VIEW_COUNT" "dir" "Desc"} [:view_count :desc]]
                            [[{:by "RATING"}] [:rating :asc]]
                            [["rating" "DESC"] [:rating :desc]]
                            ["rating" [:rating :asc]]]]
      (let [{:keys [by dir column]} (sql-sort/resolve-sort {:rating {:column :rating}
                                                            :view_count {:column :view_count}}
                                                           arg :id {})]
        (is (= expected [by dir]) (pr-str arg))
        (is (some? column)))))

  (testing "end to end through GraphQL enum input"
    (let [p (grafir/explain (compiled) "{ articles(sort: {by: VIEW_COUNT, dir: DESC}) { title } }"
                            {:ctx operator-ctx})
          [q] (:pg/sql (step-for p :articles))]
      (is (str/includes? q "ORDER BY \"_t\".\"view_count\" DESC NULLS LAST, \"_t\".\"id\" ASC")))))


(deftest public-bad-user-input-errors-test
  (let [s (compiled)
        run (fn [q] (grafir/execute s q {:ctx operator-ctx}))]
    (doseq [[label q] [["invalid cursor" "{ articles(after: \"!!!\") { title } }"]
                       ["cursor without pk" (str "{ articles(after: \"" (pg/encode-cursor {:v 1}) "\") { title } }")]
                       ["undeclared sort" "{ articles(sort: {by: TITLE}) { title } }"]
                       ["negative limit" "{ articles(first: -1) { title } }"]
                       ["offset beyond max" "{ authors(offset: 6) { name } }"]
                       ["negative offset" "{ authors(offset: -1) { name } }"]
                       ["offset on cursor-only field" "{ articles(offset: 1) { title } }"]
                       ["invalid uuid argument" "{ author(id: \"not-a-uuid\") { name } }"]]]
      (testing label
        (let [res (run q)]
          (is (nil? (:data res)))
          (is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])) (pr-str res))
          (is (not= "Internal server error" (get-in res [:errors 0 :message]))))))
    (testing "cursor on an offset-only field is a pagination mode violation"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cursor pagination is not enabled"
            (pg/compile-root-select {:table :t :columns [:id] :cursor (pg/encode-cursor {:pk 1})
                                     :pagination :offset}))))))


(deftest full-type-columns-and-unexposed-keys-test
  (let [s (compiled)]
    (testing "belongs-to FK declared only in :pg/columns is selected as a helper column"
      (let [p (grafir/explain s "{ articles { title author { name } } }" {:ctx operator-ctx})
            articles-sql (first (:pg/sql (step-for p :articles)))
            author-step (step-for p :author)]
        (is (str/includes? articles-sql "\"_t\".\"author_id\" AS \"author_id\""))
        (is (= :author_id (:step/batch-parent-key author-step)))
        (is (= :uuid (:pg/parent-key-type author-step)))
        (is (str/includes? (first (:pg/sql author-step)) "\"_t\".\"id\" = \"_p\".\"_k\""))))

    (testing "row authz over unexposed and unselected columns resolves DB names and types"
      (let [p (grafir/explain s "{ authors { name } }" {:ctx operator-ctx})
            [q arr & _] (:pg/sql (step-for p :authors))]
        (is (str/includes? q "\"_t\".\"org_id\" = ANY(?::uuid[])"))
        (is (str/includes? q "\"_t\".\"deleted_at\" IS NULL"))
        (is (types/pg-array? arr))
        (is (= :uuid (:elem-type arr)))
        ;; Set values are ordered deterministically
        (is (= [org-a org-b] (:values arr)))))

    (testing "row authz over an unselected camelCase field uses its :pg/column"
      (let [s2 (grafir/compile-schema
                 (-> (schema-def)
                     (assoc-in [:types :Author :fields :orgId] {:type :ID :pg/column :org_id :pg/type :uuid})
                     (assoc-in [:types :Author :pg/row-authz] [:= :orgId :ctx/org-id])))
            p (grafir/explain s2 "{ authors { name } }" {:ctx {:org-id (str org-a)}})
            [q param] (:pg/sql (step-for p :authors))]
        (is (str/includes? q "\"_t\".\"org_id\" = ?"))
        (is (= org-a param))))

    (testing ":requires referencing an unexposed column selects it"
      (let [s2 (grafir/compile-schema
                 (assoc-in (schema-def) [:types :Author :fields :orgLabel]
                           {:type :String
                            :requires [:org_id]
                            :resolve (fn [_ _ a] (str (:org_id a)))}))
            p (grafir/explain s2 "{ authors { orgLabel } }" {:ctx operator-ctx})]
        (is (str/includes? (first (:pg/sql (step-for p :authors))) "\"_t\".\"org_id\" AS \"org_id\""))))))


(deftest sql-authorization-parity-test
  (let [opts {:table-alias :_t :col-types {:org_id :uuid :tags [:array :text]}}]
    (testing "[:authenticated] folds statically"
      (is (= {:sql "TRUE" :params []} (sql-authz/compile-auth-pred [:authenticated] {:sub "x"} opts)))
      (is (= {:sql "FALSE" :params []} (sql-authz/compile-auth-pred [:authenticated] {} opts))))

    (testing "[:self] uses every grafir.auth principal key"
      (doseq [k [:user-id :ctx/user-id :sub :ctx/sub]]
        (is (= {:sql "\"_t\".\"id\" = ?" :params ["p"]}
               (sql-authz/compile-auth-pred [:self :id] {k "p"} opts)))))

    (testing "[:in] compiles to = ANY and fails closed on nil or empty collections"
      (is (= "\"_t\".\"org_id\" = ANY(?::uuid[])"
             (:sql (sql-authz/compile-auth-pred [:in :org_id :ctx/org-ids] {:org-ids [org-a]} opts))))
      (is (= "\"_t\".\"org_id\" = ANY(?::uuid[])"
             (:sql (sql-authz/compile-auth-pred [:in :org_id [:arg :orgs]] {} (assoc opts :args {:orgs [org-a]})))))
      (is (= "\"_t\".\"org_id\" = ANY(?::uuid[])"
             (:sql (sql-authz/compile-auth-pred [:in :org_id #{org-a}] {} opts))))
      (is (= {:sql "FALSE" :params []} (sql-authz/compile-auth-pred [:in :org_id :ctx/org-ids] {} opts)))
      (is (= {:sql "FALSE" :params []} (sql-authz/compile-auth-pred [:in :org_id :ctx/org-ids] {:org-ids []} opts)))
      (is (= {:sql "? = ANY(\"_t\".\"tags\")" :params ["x"]}
             (sql-authz/compile-auth-pred [:in :ctx/tag :tags] {:tag "x"} opts))))

    (testing "[:is-null] and := NULL semantics"
      (is (= {:sql "\"_t\".\"deleted_at\" IS NULL" :params []}
             (sql-authz/compile-auth-pred [:is-null :deleted_at] {} opts)))
      (is (= {:sql "FALSE" :params []}
             (sql-authz/compile-auth-pred [:= :org_id :ctx/org-id] {} opts)))
      (is (= {:sql "FALSE" :params []}
             (sql-authz/compile-auth-pred [:= :org_id :arg/org] {} (assoc opts :args {}))))
      (is (= {:sql "\"_t\".\"org_id\" IS NULL" :params []}
             (sql-authz/compile-auth-pred [:= :org_id nil] {} opts)))
      (is (= {:sql "\"_t\".\"org_id\" = ?" :params [org-a]}
             (sql-authz/compile-auth-pred [:= :org_id :arg/org] {} (assoc opts :args {:org (str org-a)})))))

    (testing "[:in] over a column without a known type is rejected at schema compile time"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires a known :pg/type"
            (grafir/compile-schema
              (assoc-in (schema-def) [:types :Author :pg/row-authz] [:in :team_id :ctx/teams])))))

    (testing "non-SQL predicates are rejected at schema compile time"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be compiled to SQL"
            (grafir/compile-schema
              (assoc-in (schema-def) [:types :Author :pg/row-authz] [:record-fn (fn [_ _] true)]))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be compiled to SQL"
            (grafir/compile-schema
              (-> (schema-def)
                  (assoc-in [:policies :sneaky] [:or [:role :x] [:record-fn (fn [_ _] true)]])
                  (assoc-in [:types :Query :fields :articles :pg/row-authz] :sneaky)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be compiled to SQL"
            (grafir/compile-schema
              (assoc-in (schema-def) [:types :Author :fields :email :auth] [:record-fn (fn [_ _] true)])))))))


(deftest masked-column-static-allow-test
  (let [s (compiled)]
    (testing "an operator (mask rule statically :allow) may filter and sort by the masked column"
      (is (some? (grafir/explain s "{ authors(filter: {email: \"a@b.test\"}) { name } }" {:ctx operator-ctx})))
      (is (some? (grafir/explain s "{ authors(filter: {search: \"al\"}) { name } }" {:ctx operator-ctx}))))
    (testing "a non-operator is rejected at plan time"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot filter on masked column"
            (grafir/explain s "{ authors(filter: {email: \"a@b.test\"}) { name } }" {:ctx member-ctx})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot filter on masked column"
            (grafir/explain s "{ authors(filter: {search: \"al\"}) { name } }" {:ctx member-ctx})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot filter on masked column"
            (grafir/explain s "{ authorByEmail(email: \"a@b.test\") { name } }" {:ctx member-ctx})))
      (let [res (grafir/execute s "{ authors(filter: {email: \"a@b.test\"}) { name } }" {:ctx member-ctx})]
        (is (re-find #"masked column" (get-in res [:errors 0 :message])))))))


(deftest expanded-filters-test
  (let [p (grafir/explain (compiled) "{ authors(filter: {search: \"%al%\", deleted: false}) { name } }"
                          {:ctx operator-ctx})
        [q & params] (:pg/sql (step-for p :authors))]
    (is (str/includes? q "\"_t\".\"deleted_at\" IS NOT NULL"))
    (is (str/includes? q "(\"_t\".\"name\" ILIKE ? OR \"_t\".\"email\" ILIKE ?)"))
    ;; Each column binds with its own type: citext email, text name
    (is (= 1 (count (filter #(and (instance? PGobject %) (= "%al%" (.getValue ^PGobject %))) params))))
    (is (= 1 (count (filter #(= "%al%" %) params))))))


(deftest nullable-keyset-sql-test
  (let [base {:table :articles
              :pk :id
              :pk-type :uuid
              :columns [{:field :id :column :id :pg-type :uuid}]
              :sorts-spec {:rating {:column :rating :pg-type :int4}}
              :field-max 10}]
    (doseq [dir [:asc :desc]]
      (testing (str "non-null cursor value includes the trailing NULL group (" dir ")")
        (let [[q & params] (pg/compile-root-select
                             (assoc base :sort {:by :rating :dir dir}
                                    :cursor (pg/encode-cursor {:v 3 :pk u1})))]
          (is (str/includes? q (str "\"_t\".\"rating\" " (if (= :asc dir) "ASC" "DESC") " NULLS LAST")))
          (is (str/includes? q (str "(\"_t\".\"rating\" " (if (= :asc dir) ">" "<")
                                    " ? OR (\"_t\".\"rating\" = ? AND \"_t\".\"id\" > ?) OR \"_t\".\"rating\" IS NULL)")))
          (is (= [3 3 u1 10] params))))
      (testing (str "NULL cursor value advances only within the NULL group (" dir ")")
        (let [[q & params] (pg/compile-root-select
                             (assoc base :sort {:by :rating :dir dir}
                                    :cursor (pg/encode-cursor {:v nil :pk u1})))]
          (is (str/includes? q "(\"_t\".\"rating\" IS NULL AND \"_t\".\"id\" > ?)"))
          (is (= [u1 10] params)))))))


(deftest connection-plan-test
  (let [s (compiled)
        p (grafir/explain s "{ articleConnection(first: 5) { edges { cursor node { title author { name } } } pageInfo { hasNextPage endCursor } } }"
                          {:ctx operator-ctx})
        step (step-for p :articleConnection)
        [q & params] (:pg/sql step)]
    (testing "fetches n + 1 rows and selects cursor helper columns"
      (is (= :pg/root-select (:step/kind step)))
      (is (= {:page-size 5 :has-previous? false} (:pg/connection step)))
      (is (= 6 (last params)))
      (is (str/includes? q "\"_t\".\"id\" AS \"_grafir_cursor_pk\""))
      (is (str/includes? q "\"_t\".\"author_id\" AS \"author_id\"")))
    (testing "the page size is capped by the edges list max"
      (let [p2 (grafir/explain s "{ articleConnection(first: 500) { edges { cursor } } }" {:ctx operator-ctx})]
        (is (= 26 (last (:pg/sql (step-for p2 :articleConnection)))))))
    (testing "the node relation is planned as a child batch step"
      (is (= :pg/batch-select (:step/kind (step-for p :author)))))
    (testing "cursors over a masked or guarded column are rejected for non-privileged callers"
      (let [s2 (grafir/compile-schema
                 (assoc-in (schema-def) [:types :Article :fields :rating :auth] :operator))]
        (is (some? (grafir/explain s2 "{ articleConnection(sort: {by: RATING}) { edges { cursor } } }"
                                   {:ctx operator-ctx})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"masked column"
              (grafir/explain s2 "{ articleConnection(sort: {by: RATING}) { edges { cursor } } }"
                              {:ctx member-ctx})))))))


(deftest output-type-alignment-test
  (testing "values bound to String or ID render as strings, custom scalars stay typed"
    (let [inst (Instant/parse "2026-05-01T10:00:00Z")]
      (is (= "9007199254740993" (types/adapt-output :int8 :String 9007199254740993)))
      (is (= "9007199254740993" (types/adapt-output :int8 :ID 9007199254740993)))
      (is (= 9007199254740993 (types/adapt-output :int8 :Long 9007199254740993)))
      (is (= "2026-05-01T10:00:00Z" (types/adapt-output :timestamptz :String inst)))
      (is (= inst (types/adapt-output :timestamptz :DateTime inst)))
      (is (= "{\"a\":1}" (types/adapt-output :jsonb :String {:a 1})))
      (is (= {:a 1} (types/adapt-output :jsonb :JSON {:a 1})))
      (is (= "2026-05-01" (types/adapt-output :date :String (LocalDate/parse "2026-05-01"))))
      (is (= ["1" "2"] (types/adapt-output [:array :int8] :String [1 2]))))))


(deftest practical-types-test
  (testing "date, citext, int2, float4, and inet encode and decode"
    (is (= (LocalDate/parse "2026-05-01") (types/encode-param :date "2026-05-01")))
    (is (= (LocalDate/parse "2026-05-01") (types/decode-value :date (java.sql.Date/valueOf "2026-05-01"))))
    (is (= "citext" (.getType ^PGobject (types/encode-param :citext "A@B.test"))))
    (is (= "a@b.test" (types/decode-value :citext "a@b.test")))
    (is (= (short 3) (types/encode-param :int2 3)))
    (is (= (float 1.5) (types/encode-param :float4 1.5)))
    (is (= "inet" (.getType ^PGobject (types/encode-param :inet "10.0.0.1"))))
    (is (= "10.0.0.1" (types/decode-value :inet (doto (PGobject.) (.setType "inet") (.setValue "10.0.0.1")))))
    (is (= :Int (types/pg-type->graphql-type :int2)))
    (is (= :String (types/pg-type->graphql-type :date))))

  (testing "custom type mappers register through the adapter"
    (let [a (pg/adapter {:type-mappers {:macaddr {:sql "macaddr"
                                                  :encode (fn [v] (str/lower-case v))
                                                  :decode (fn [v] (str/upper-case (str v)))}}})
          fdef {:type :String :pg/type :macaddr}]
      (is (= {:pg/column :mac :pg/type :macaddr}
             (adapter/compile-field a :Article :mac fdef {})))
      (is (thrown? clojure.lang.ExceptionInfo
            (adapter/compile-field (pg/adapter) :Article :mac fdef {})))
      (is (thrown? clojure.lang.ExceptionInfo
            (pg/adapter {:type-mappers {:bad {:sql "bad; drop"}}}))))))


(deftest raw-row-field-read-test
  (let [s (compiled)
        a (get-in s [:adapters :pg])
        fdef (get-in s [:types :Article :fields :viewCount])
        meta-def (get-in s [:types :Article :fields :meta])
        typed-def (get-in s [:types :Article :fields :createdAtTyped])
        pg-json (doto (PGobject.) (.setType "jsonb") (.setValue "{\"k\":\"v\"}"))
        ts (java.sql.Timestamp/from (Instant/parse "2026-05-01T10:00:00Z"))]
    (testing "snake_case keys and table-qualified keys resolve through :pg/column"
      (is (= "3000000000" (adapter/read-field-value a {:field-name :viewCount :field-def fdef}
                                                    {:view_count 3000000000})))
      (is (= "7" (adapter/read-field-value a {:field-name :viewCount :field-def fdef}
                                           {:articles/view_count 7}))))
    (testing "raw driver values decode through :pg/type"
      (is (= "{\"k\":\"v\"}" (adapter/read-field-value a {:field-name :meta :field-def meta-def}
                                                       {:meta pg-json})))
      (is (= (Instant/parse "2026-05-01T10:00:00Z")
             (adapter/read-field-value a {:field-name :createdAtTyped :field-def typed-def}
                                       {:created_at ts}))))))


(deftest compile-time-auth-cursor-and-filter-spec-validation-test
  (testing "GC-11: rejects :auth referencing a physical :pg/column absent from :fields and :pg/columns"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"physical :pg/column|view_count"
          (grafir/compile-schema
            (assoc-in (schema-def) [:types :Article :fields :title :auth] [:= :view_count 0]))))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"undeclared|missing_col"
          (grafir/compile-schema
            (assoc-in (schema-def) [:types :Article :auth] [:self :missing_col]))))
    (is (some? (grafir/compile-schema
                 (assoc-in (schema-def) [:types :Article :fields :title :auth] [:self :author_id]))))
    (is (some? (grafir/compile-schema
                 (assoc-in (schema-def) [:types :Article :fields :title :auth] [:= :viewCount 0])))))

  (testing "FB-53: cursor-enabled fields require known :pg/type on primary key and all :pg/sorts columns"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"primary key"
          (grafir/compile-schema
            (-> (schema-def)
                (update-in [:types :Article] dissoc :pg/pk-type)
                (update-in [:types :Article :fields :id] dissoc :pg/type)))))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"sort column"
          (grafir/compile-schema
            (update-in (schema-def) [:types :Article :fields :rating] dissoc :pg/type))))
    (is (some? (grafir/compile-schema
                 (-> (schema-def)
                     (update-in [:types :Article :fields :rating] dissoc :pg/type)
                     (assoc-in [:types :Query :fields :articles :pg/sorts :rating :pg-type] :int4)
                     (assoc-in [:types :Query :fields :articleConnection :pg/sorts :rating :pg-type] :int4))))))

  (testing "FB-56: filter map specs require exclusively one of :op or :ops"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"either :op or :ops"
          (grafir/compile-schema
            (assoc-in (schema-def) [:types :Query :fields :authors :pg/filters :email] {:column :email}))))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"both :op and :ops"
          (grafir/compile-schema
            (assoc-in (schema-def) [:types :Query :fields :authors :pg/filters :email]
                      {:column :email :op := :ops #{:= :!=}}))))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"non-empty"
          (grafir/compile-schema
            (assoc-in (schema-def) [:types :Query :fields :authors :pg/filters :email]
                      {:column :email :ops #{}}))))))
