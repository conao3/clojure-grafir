(ns ^:integration grafir.pg.authz-differential-pg-test
  "Differential test: a grafir.auth rule decides the same rows through
   in-memory three-valued evaluation and through its compiled SQL predicate on
   live PostgreSQL, including NULL columns, missing context values, and
   negation."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [clojure.test.check :as tc]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.auth :as auth]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.sql.authz :as sql-authz]
    [next.jdbc :as jdbc]))


(set! *warn-on-reflection* true)


(def ^:private db-spec
  {:dbtype "postgresql"
   :host (or (System/getenv "GRAFIR_PG_HOST") "127.0.0.1")
   :port (Integer/parseInt (or (System/getenv "GRAFIR_PG_PORT") "5432"))
   :dbname (or (System/getenv "GRAFIR_PG_DB") "grafir_test")
   :user (or (System/getenv "GRAFIR_PG_USER") "postgres")
   :password (or (System/getenv "GRAFIR_PG_PASSWORD") "")})


(def ^:private ^:dynamic *ds* nil)


(def ^:private rows
  "Every combination of NULL and non-NULL values the rules can observe."
  (vec (map-indexed
         (fn [i [owner other members]]
           {:id i :owner owner :other other :members members})
         (for [owner [nil "a" "b"]
               other [nil "a"]
               members [nil [] ["a"] ["b" "a"]]]
           [owner other members]))))


(defn- setup!
  [ds]
  (jdbc/execute! ds ["DROP TABLE IF EXISTS authz_rows"])
  (jdbc/execute! ds ["CREATE TABLE authz_rows (id int4 PRIMARY KEY, owner text, other text, members text[])"])
  (doseq [{:keys [id owner other members]} rows]
    (jdbc/execute! ds ["INSERT INTO authz_rows (id, owner, other, members) VALUES (?, ?, ?, ?::text[])"
                       id owner other
                       (when (some? members)
                         (str "{" (apply str (interpose "," members)) "}"))])))


(use-fixtures :once
  (fn [f]
    (let [ds (jdbc/get-datasource db-spec)]
      (setup! ds)
      (try
        (binding [*ds* ds] (f))
        (finally
          (jdbc/execute! ds ["DROP TABLE IF EXISTS authz_rows"]))))))


(def ^:private gen-atom
  (gen/elements [:allow :deny [:authenticated] [:role :admin] [:self :owner]
                 [:is-null :owner] [:is-null :other]
                 [:= :owner :ctx/tenant] [:= :owner :other] [:= :owner nil] [:= :owner "a"]
                 [:= :ctx/tenant "a"] [:= :ctx/tenant :ctx/other]
                 [:in :owner :ctx/orgs] [:in :owner #{"a"}] [:in :ctx/tenant :ctx/orgs]
                 [:in :ctx/tenant :members] [:in "a" :members]]))


(def ^:private gen-rule
  (gen/recursive-gen
    (fn [inner]
      (gen/one-of
        [(gen/fmap (fn [p] [:not p]) inner)
         (gen/fmap (fn [ps] (into [:and] ps)) (gen/vector inner 1 3))
         (gen/fmap (fn [ps] (into [:or] ps)) (gen/vector inner 1 3))]))
    gen-atom))


(def ^:private gen-ctx
  (gen/let [user (gen/elements [nil "" "a" "b"])
            tenant (gen/elements [nil "a" "b"])
            other (gen/elements [nil "a"])
            admin? gen/boolean
            orgs (gen/elements [nil #{} #{"a"} ["b" "a"] "a"])]
    (cond-> {:tenant tenant :other other :orgs orgs}
      (some? user) (assoc :user-id user)
      admin? (assoc :roles #{:admin}))))


(defn- sql-allowed-ids
  [rule ctx]
  (let [{pred :sql params :params}
        (sql-authz/compile-auth-pred rule ctx {:table-alias :_t
                                               :col-types {:owner :text
                                                           :other :text
                                                           :members [:array :text]}})]
    (into #{}
          (map (fn [row] (some (fn [[k v]] (when (= "id" (name k)) v)) row)))
          (pg-exec/execute-sql
            *ds*
            (into [(str "SELECT \"_t\".\"id\" AS id FROM authz_rows AS \"_t\" WHERE " pred)]
                  params)))))


(defn- memory-allowed-ids
  [rule ctx]
  (into #{}
        (comp (filter #(auth/eval-record rule ctx %))
              (map :id))
        rows))


(deftest ^:integration sql-and-memory-authorization-agree-test
  (let [result (tc/quick-check
                 300
                 (prop/for-all [rule gen-rule
                                ctx gen-ctx]
                               (= (memory-allowed-ids rule ctx)
                                  (sql-allowed-ids rule ctx))))]
    (is (true? (:pass? result))
        (pr-str (select-keys result [:shrunk :seed])))))


(deftest ^:integration negation-never-grants-a-fail-closed-row-test
  (doseq [[rule ctx] [[[:not [:self :owner]] {}]
                      [[:not [:self :owner]] {:user-id ""}]
                      [[:not [:= :owner :ctx/tenant]] {}]
                      [[:not [:in :owner :ctx/orgs]] {}]
                      [[:not [:in :owner :ctx/orgs]] {:orgs "a"}]]]
    (is (= #{} (sql-allowed-ids rule ctx)) (pr-str rule ctx))
    (is (= #{} (memory-allowed-ids rule ctx)) (pr-str rule ctx)))
  (let [not-owner-a (sql-allowed-ids [:not [:self :owner]] {:user-id "a"})]
    (is (= not-owner-a (memory-allowed-ids [:not [:self :owner]] {:user-id "a"})))
    (is (= #{"b"} (into #{} (map #(:owner (nth rows %))) not-owner-a))
        "a NULL owner is neither the principal nor provably someone else")))
