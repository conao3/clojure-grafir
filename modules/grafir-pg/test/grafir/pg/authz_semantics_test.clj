(ns grafir.pg.authz-semantics-test
  "Offline tests for three-valued SQL authorization, NULL rules of filters and
   :pg/args, row rule composition, and fail-closed search over guarded
   columns."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.pg.core :as pg]
    [grafir.pg.sql.authz :as sql-authz]
    [grafir.pg.sql.filter :as sql-filter]))


(def ^:private auth-opts
  {:table-alias :_t
   :col-types {:owner_id :text :org_id :text :members [:array :text]}})


(defn- pred
  ([rule ctx]
   (pred rule ctx nil))
  ([rule ctx args]
   (sql-authz/compile-auth-pred rule ctx (assoc auth-opts :args args))))


(deftest negated-fail-closed-comparisons-stay-unknown-test
  (testing "a top-level failed-closed comparison is FALSE"
    (is (= {:sql "FALSE" :params []} (pred [:self :owner_id] {})))
    (is (= {:sql "FALSE" :params []} (pred [:= :owner_id :ctx/tenant] {})))
    (is (= {:sql "FALSE" :params []} (pred [:in :org_id :ctx/orgs] {}))))
  (testing "under [:not] it never becomes TRUE"
    (is (= {:sql "FALSE" :params []} (pred [:not [:self :owner_id]] {})))
    (is (= {:sql "FALSE" :params []} (pred [:not [:= :owner_id :ctx/tenant]] {})))
    (is (= {:sql "FALSE" :params []} (pred [:not [:= :owner_id :arg/owner]] {} {})))
    (is (= {:sql "FALSE" :params []} (pred [:not [:in :org_id :ctx/orgs]] {})))
    (is (= {:sql "(NOT ((NULL::boolean OR \"_t\".\"owner_id\" IS NULL)))" :params []}
           (pred [:not [:or [:self :owner_id] [:is-null :owner_id]]] {}))
        "inside a residual it is SQL unknown"))
  (testing "a definite denial still negates"
    (is (= {:sql "TRUE" :params []} (pred [:not [:role :banned]] {})))
    (is (= {:sql "TRUE" :params []} (pred [:not [:in :org_id :ctx/orgs]] {:orgs #{}})))
    (is (= {:sql "TRUE" :params []} (pred [:not [:and [:role :banned] [:self :owner_id]]] {}))))
  (testing "a present principal compiles the comparison, leaving NULL columns to SQL"
    (is (= {:sql "(NOT (\"_t\".\"owner_id\" = ?))" :params ["u1"]}
           (pred [:not [:self :owner_id]] {:user-id "u1"}))))
  (testing "a nil value against an array column follows NULL = ANY(col)"
    (is (= {:sql "(CASE WHEN cardinality(\"_t\".\"members\") = 0 THEN FALSE ELSE NULL::boolean END)"
            :params []}
           (pred [:in :ctx/user-id :members] {}))
        "kept as a residual, since an empty array makes the membership false")))


(deftest filter-and-arg-null-rules-test
  (let [spec {:status {:column :status :ops #{:= :!= :is-null}}}]
    (testing ":= with null matches nothing"
      (is (= [{:sql "FALSE" :params []}]
             (sql-filter/compile-filters spec {:status {:= nil}} :_t {}))))
    (testing ":!= is NULL-safe for values and matches nothing for null"
      (is (= [{:sql "\"_t\".\"status\" IS DISTINCT FROM ?" :params ["draft"]}]
             (sql-filter/compile-filters spec {:status {:!= "draft"}} :_t {})))
      (is (= [{:sql "FALSE" :params []}]
             (sql-filter/compile-filters spec {:status {:!= nil}} :_t {}))))
    (testing ":is-null is the only NULL check"
      (is (= [{:sql "\"_t\".\"status\" IS NULL" :params []}]
             (sql-filter/compile-filters spec {:status {:is-null true}} :_t {})))
      (is (= [{:sql "\"_t\".\"status\" IS NOT NULL" :params []}]
             (sql-filter/compile-filters spec {:status {:is-null false}} :_t {})))))
  (testing ":pg/args follow the same rules"
    (is (= [{:sql "\"_t\".\"status\" IS DISTINCT FROM ?" :params ["draft"]}]
           (sql-filter/compile-arg-predicates {:not {:column :status :op :!=}} {:not "draft"} :_t {} {})))
    (is (= [{:sql "FALSE" :params []}]
           (sql-filter/compile-arg-predicates {:not {:column :status :op :!=}} {:not nil} :_t {} {})))))


;; ---------------------------------------------------------------------------
;; Row rule composition
;; ---------------------------------------------------------------------------

(defn- notes-schema
  [note-fields query-field]
  (grafir/compile-schema
    {:adapters {:pg (pg/adapter)}
     :types {:NoteFilter {:kind :input-object
                          :fields {:rating {:type :Int}
                                   :title {:type :String}
                                   :private_note {:type :String}}}
             :Note {:adapter :pg
                    :pg/table :notes
                    :pg/pk :id
                    :pg/pk-type :int4
                    :pg/columns {:tenant_id :text :owner_id :text}
                    :pg/row-authz [:= :tenant_id :ctx/tenant]
                    :fields (merge {:id {:type [:non-null :Int] :pg/type :int4}
                                    :title {:type :String :pg/type :text}}
                                   note-fields)}
             :Query {:fields {:notes (merge {:type [:list :Note]
                                             :adapter :pg
                                             :args {:filter {:type :NoteFilter}
                                                    :sort {:type :String}
                                                    :after {:type :String}}}
                                            query-field)}}}}))


(defn- notes-sql
  [schema query ctx]
  (get-in (grafir/explain schema query {:ctx ctx}) [:plan/steps 0 :pg/sql]))


(deftest field-row-rule-narrows-type-row-rule-test
  (let [ctx {:tenant "t1" :user-id "u1"}
        type-only (notes-sql (notes-schema {} {}) "{ notes { id } }" ctx)
        both (notes-sql (notes-schema {} {:pg/row-authz [:self :owner_id]}) "{ notes { id } }" ctx)
        same (notes-sql (notes-schema {} {:pg/row-authz [:= :tenant_id :ctx/tenant]}) "{ notes { id } }" ctx)]
    (is (str/includes? (first type-only) "WHERE \"_t\".\"tenant_id\" = ?"))
    (is (= ["t1"] (vec (butlast (rest type-only)))))
    (testing "both rules apply, the type rule first"
      (is (str/includes? (first both) "WHERE (\"_t\".\"tenant_id\" = ? AND \"_t\".\"owner_id\" = ?)"))
      (is (= ["t1" "u1"] (vec (butlast (rest both))))))
    (testing "an identical field rule is not repeated"
      (is (= type-only same)))
    (testing "a field rule cannot widen a failing type rule"
      (is (str/includes? (first (notes-sql (notes-schema {} {:pg/row-authz :allow}) "{ notes { id } }" {}))
                         "WHERE FALSE")))))


;; ---------------------------------------------------------------------------
;; Guarded columns in search conditions
;; ---------------------------------------------------------------------------

(def ^:private guarded-query-field
  {:pg/filters {:rating {:column :rating :op :=}
                :title {:column :title :op :=}}
   :pg/sorts {:rating :rating :title :title}})


(defn- guarded-schema
  [rating-extra]
  (notes-schema {:rating (merge {:type :Int :pg/type :int4 :auth [:role :reviewer]} rating-extra)}
                guarded-query-field))


(deftest erroring-guarded-column-is-blocked-in-search-conditions-test
  (let [schema (guarded-schema {})
        ctx {:tenant "t1"}
        reviewer (assoc ctx :roles #{:reviewer})]
    (testing "an :on-deny :error column cannot be filtered, sorted, or paged over when unauthorized"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot filter on masked column"
            (grafir/explain schema "{ notes(filter: {rating: 5}) { id } }" {:ctx ctx})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot sort on masked column"
            (grafir/explain schema "{ notes(sort: \"rating\") { id } }" {:ctx ctx}))))
    (testing "the request error is public"
      (is (re-find #"Cannot filter on masked column"
                   (get-in (grafir/execute schema "{ notes(filter: {rating: 5}) { id } }" {:ctx ctx})
                           [:errors 0 :message]))))
    (testing "unguarded columns and statically authorized callers are unaffected"
      (is (some? (notes-sql schema "{ notes(filter: {title: \"a\"}, sort: \"title\") { id } }" ctx)))
      (is (some? (notes-sql schema "{ notes(filter: {rating: 5}, sort: \"rating\") { id } }" reviewer))))))


(deftest guarded-column-search-opt-in-test
  (let [schema (guarded-schema {:pg/allow-filter-when-unauthorized? true})
        ctx {:tenant "t1"}]
    (testing "the opt-in allows filter and sort conditions"
      (is (str/includes? (first (notes-sql schema "{ notes(filter: {rating: 5}) { id } }" ctx))
                         "\"_t\".\"rating\" = ?"))
      (is (str/includes? (first (notes-sql schema "{ notes(sort: \"rating\") { id } }" ctx))
                         "ORDER BY \"_t\".\"rating\"")))
    (testing "cursor pagination stays blocked, since a cursor carries the sort value"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot use cursor pagination over masked column"
            (grafir/explain schema "{ notes(sort: \"rating\", after: \"abc\") { id } }"
                            {:ctx ctx}))))
    (testing "selecting the column is still denied"
      (is (= :deny (get-in (grafir/explain schema "{ notes { rating } }" {:ctx ctx})
                           [:plan/shape :fields 0 :children 0 :static-auth]))))))


(deftest search-opt-in-validation-test
  (testing "the opt-in must be a boolean"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":pg/allow-filter-when-unauthorized\?"
          (guarded-schema {:pg/allow-filter-when-unauthorized? :yes}))))
  (testing "the opt-in is rejected on a masked column"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":on-deny :mask"
          (guarded-schema {:on-deny :mask
                           :pg/allow-filter-when-unauthorized? true})))))
