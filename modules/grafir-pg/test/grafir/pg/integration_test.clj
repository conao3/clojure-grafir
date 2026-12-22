(ns ^:integration grafir.pg.integration-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [grafir.adapter :as adapter]
    [grafir.pg.core :as pg]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.types :as types]
    [next.jdbc :as jdbc])
  (:import
    (java.time
      Instant)
    (java.util
      UUID)))


(set! *warn-on-reflection* true)


(def ^:private db-spec
  {:dbtype "postgresql"
   :host (or (System/getenv "GRAFIR_PG_HOST") "127.0.0.1")
   :port (Integer/parseInt (or (System/getenv "GRAFIR_PG_PORT") "5432"))
   :dbname (or (System/getenv "GRAFIR_PG_DB") "grafir_test")
   :user (or (System/getenv "GRAFIR_PG_USER") "postgres")
   :password (or (System/getenv "GRAFIR_PG_PASSWORD") "")})


(def ^:private ^:dynamic *ds* nil)

(def ^:private u-alice (UUID/fromString "10000000-0000-0000-0000-000000000001"))
(def ^:private u-bob (UUID/fromString "10000000-0000-0000-0000-000000000002"))
(def ^:private u-carol (UUID/fromString "10000000-0000-0000-0000-000000000003"))

(def ^:private p-a1 (UUID/fromString "20000000-0000-0000-0000-000000000001"))
(def ^:private p-a2 (UUID/fromString "20000000-0000-0000-0000-000000000002"))
(def ^:private p-a3 (UUID/fromString "20000000-0000-0000-0000-000000000003"))
(def ^:private p-b1 (UUID/fromString "20000000-0000-0000-0000-000000000004"))
(def ^:private p-b2 (UUID/fromString "20000000-0000-0000-0000-000000000005"))
(def ^:private p-b3 (UUID/fromString "20000000-0000-0000-0000-000000000006"))

(def ^:private t-clj (UUID/fromString "30000000-0000-0000-0000-000000000001"))
(def ^:private t-pg (UUID/fromString "30000000-0000-0000-0000-000000000002"))
(def ^:private t-gql (UUID/fromString "30000000-0000-0000-0000-000000000003"))


(defn- setup-schema!
  [ds]
  (jdbc/execute! ds ["DROP TABLE IF EXISTS post_tags, tags, posts, users CASCADE"])
  (jdbc/execute! ds ["DROP TYPE IF EXISTS post_status CASCADE"])
  (jdbc/execute! ds ["CREATE TYPE post_status AS ENUM ('draft', 'published', 'archived')"])
  (jdbc/execute! ds ["CREATE TABLE users (
                        id uuid PRIMARY KEY,
                        name text NOT NULL,
                        email text,
                        tenant_id text NOT NULL,
                        score numeric(10, 2) NOT NULL,
                        metadata jsonb NOT NULL,
                        roles text[] NOT NULL,
                        created_at timestamptz NOT NULL
                      )"])
  (jdbc/execute! ds ["CREATE TABLE posts (
                        id uuid PRIMARY KEY,
                        author_id uuid NOT NULL REFERENCES users(id),
                        title text NOT NULL,
                        status post_status NOT NULL,
                        view_count int4 NOT NULL,
                        created_at timestamptz NOT NULL
                      )"])
  (jdbc/execute! ds ["CREATE TABLE tags (
                        id uuid PRIMARY KEY,
                        name text NOT NULL
                      )"])
  (jdbc/execute! ds ["CREATE TABLE post_tags (
                        post_id uuid NOT NULL REFERENCES posts(id),
                        tag_id uuid NOT NULL REFERENCES tags(id),
                        PRIMARY KEY (post_id, tag_id)
                      )"])
  ;; Seed users
  (with-open [conn (jdbc/get-connection ds)]
    (doseq [[id nm email tenant score meta roles ts]
            [[u-alice "Alice" "alice@acme.test" "acme" 98.50M {:tier "pro" :verified true} ["admin" "editor"] "2026-01-01T00:00:00Z"]
             [u-bob "Bob" "bob@acme.test" "acme" 72.25M {:tier "free" :verified false} ["member"] "2026-01-02T00:00:00Z"]
             [u-carol "Carol" "carol@other.test" "other" 50.00M {:tier "pro" :verified true} ["member"] "2026-01-03T00:00:00Z"]]]
      (jdbc/execute! conn
                     ["INSERT INTO users (id, name, email, tenant_id, score, metadata, roles, created_at)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                      id nm email tenant score
                      (types/encode-param conn :jsonb meta)
                      (types/encode-param conn [:array :text] roles)
                      (types/encode-param conn :timestamptz ts)]))
    ;; Seed posts (3 for Alice, 3 for Bob)
    (doseq [[id author title status views ts]
            [[p-a1 u-alice "Alice Post 1" :published 10 "2026-02-01T00:00:00Z"]
             [p-a2 u-alice "Alice Post 2" :published 20 "2026-02-02T00:00:00Z"]
             [p-a3 u-alice "Alice Post 3" :draft 5 "2026-02-03T00:00:00Z"]
             [p-b1 u-bob "Bob Post 1" :published 30 "2026-02-01T12:00:00Z"]
             [p-b2 u-bob "Bob Post 2" :published 40 "2026-02-02T12:00:00Z"]
             [p-b3 u-bob "Bob Post 3" :archived 15 "2026-02-03T12:00:00Z"]]]
      (jdbc/execute! conn
                     ["INSERT INTO posts (id, author_id, title, status, view_count, created_at)
                       VALUES (?, ?, ?, ?, ?, ?)"
                      id author title
                      (types/encode-param conn [:pg-enum :post_status] status)
                      (int views)
                      (types/encode-param conn :timestamptz ts)]))
    ;; Seed tags and post_tags
    (doseq [[id nm] [[t-clj "clojure"] [t-pg "postgresql"] [t-gql "graphql"]]]
      (jdbc/execute! conn ["INSERT INTO tags (id, name) VALUES (?, ?)" id nm]))
    (doseq [[pid tid] [[p-a1 t-clj] [p-a1 t-pg] [p-a1 t-gql]
                       [p-a2 t-clj]
                       [p-b1 t-pg] [p-b1 t-gql]]]
      (jdbc/execute! conn ["INSERT INTO post_tags (post_id, tag_id) VALUES (?, ?)" pid tid]))))


(defn- with-pg-fixture
  [f]
  (let [ds (jdbc/get-datasource db-spec)]
    (setup-schema! ds)
    (binding [*ds* ds]
      (f))))


(use-fixtures :each with-pg-fixture)


(deftest ^:integration typed-decoding-and-pg-types-test
  (let [pg-adapter (pg/adapter {:pg/datasource *ds*})
        step (adapter/plan-step
               pg-adapter
               {:step/id 0
                :step/level 0
                :kind :root
                :table :users
                :pk :id
                :pk-type :uuid
                :columns [{:field :id :column :id :pg-type :uuid}
                          {:field :name :column :name :pg-type :text}
                          {:field :score :column :score :pg-type :numeric}
                          {:field :metadata :column :metadata :pg-type :jsonb}
                          {:field :roles :column :roles :pg-type [:array :text]}
                          {:field :created_at :column :created_at :pg-type :timestamptz}]
                :field-max 10})
        rows (adapter/execute-step pg-adapter {} step nil)
        alice (first rows)]
    (is (= 3 (count rows)))
    (is (= u-alice (:id alice)))
    (is (instance? UUID (:id alice)))
    (is (= 98.50M (:score alice)))
    (is (instance? BigDecimal (:score alice)))
    (is (= {:tier "pro" :verified true} (:metadata alice)))
    (is (= ["admin" "editor"] (:roles alice)))
    (is (= (Instant/parse "2026-01-01T00:00:00Z") (:created_at alice)))
    (is (instance? Instant (:created_at alice)))))


(deftest ^:integration per-parent-top-n-lateral-and-cursor-test
  (let [pg-adapter (pg/adapter {:pg/datasource *ds*})
        parent-rows [{:id u-alice} {:id u-bob}]
        ;; Request top 2 posts per parent ordered by created_at DESC
        step-page-1 (adapter/plan-step
                      pg-adapter
                      {:step/id 1
                       :step/level 1
                       :kind :child
                       :table :posts
                       :pk :id
                       :pk-type :uuid
                       :fk :author_id
                       :parent-key-field :id
                       :parent-key-type :uuid
                       :columns [{:field :id :column :id :pg-type :uuid}
                                 {:field :title :column :title :pg-type :text}
                                 {:field :status :column :status :pg-type [:pg-enum :post_status]}
                                 {:field :view_count :column :view_count :pg-type :int4}
                                 {:field :created_at :column :created_at :pg-type :timestamptz}]
                       :sorts-spec {:created_at {:column :created_at :pg-type :timestamptz}}
                       :sort {:by :created_at :dir :desc}
                       :limit 2
                       :field-max 10})
        grouped (adapter/execute-step pg-adapter {} step-page-1 parent-rows)]
    (testing "each parent gets its own Top-2 slice (4 total, not 2 global)"
      (is (= ["Alice Post 3" "Alice Post 2"] (mapv :title (get grouped u-alice))))
      (is (= [:draft :published] (mapv :status (get grouped u-alice))))
      (is (= ["Bob Post 3" "Bob Post 2"] (mapv :title (get grouped u-bob))))
      (is (= [:archived :published] (mapv :status (get grouped u-bob)))))

    (testing "cursor pagination fetches the remaining post deterministically"
      (let [last-alice (last (get grouped u-alice))
            cursor (pg/encode-cursor {:v (:created_at last-alice) :pk (:id last-alice)})
            step-page-2 (adapter/plan-step
                          pg-adapter
                          {:step/id 2
                           :step/level 1
                           :kind :child
                           :table :posts
                           :pk :id
                           :pk-type :uuid
                           :fk :author_id
                           :parent-key-field :id
                           :parent-key-type :uuid
                           :columns [{:field :id :column :id :pg-type :uuid}
                                     {:field :title :column :title :pg-type :text}
                                     {:field :created_at :column :created_at :pg-type :timestamptz}]
                           :sorts-spec {:created_at {:column :created_at :pg-type :timestamptz}}
                           :sort {:by :created_at :dir :desc}
                           :cursor cursor
                           :limit 2
                           :field-max 10})
            page-2 (adapter/execute-step pg-adapter {} step-page-2 [{:id u-alice}])]
        (is (= ["Alice Post 1"] (mapv :title (get page-2 u-alice))))))))


(deftest ^:integration batched-connection-reuses-cursor-projection-test
  (let [pg-adapter (pg/adapter {:pg/datasource *ds*})
        spec {:kind :child
              :connection? true
              :table :posts
              :pk :id
              :pk-type :uuid
              :fk :author_id
              :parent-key-type :uuid
              :columns [{:field :title :pg-type :text
                         :auth [:= :author_id :ctx/viewer]
                         :on-deny :mask}]
              :col-types {:status [:pg-enum :post_status]}
              :row-authz [:= :status "published"]
              :ctx {:ctx/viewer u-alice}
              :limit 1}
        step (adapter/plan-step pg-adapter spec)
        two-column-step (-> step
                            (assoc :pg/sql (pg/compile-child-batch-select spec))
                            (assoc-in [:pg/field-types :_grafir_cursor_pk] :uuid)
                            (update :pg/connection dissoc :shared-cursor-column?))
        parents (mapv #(hash-map :id %) [u-bob u-alice (str u-alice) nil u-carol u-bob "invalid"])
        grouped (adapter/execute-step pg-adapter {} step parents)
        alice (get grouped u-alice)
        bob (get grouped u-bob)
        cursor-a (pg/encode-cursor {:v p-a1 :pk p-a1})
        cursor-b (pg/encode-cursor {:v p-b1 :pk p-b1})]
    (is (= (adapter/execute-step pg-adapter {} two-column-step parents) grouped))
    (is (= {:edges [{:node {:title "Alice Post 1"} :cursor cursor-a}]
            :pageInfo {:hasNextPage true :hasPreviousPage false
                       :startCursor cursor-a :endCursor cursor-a}}
           alice
           (get grouped (str u-alice))))
    (is (= {:edges [{:node {:title nil} :cursor cursor-b}]
            :pageInfo {:hasNextPage true :hasPreviousPage false
                       :startCursor cursor-b :endCursor cursor-b}}
           bob))
    (is (= {:edges []
            :pageInfo {:hasNextPage false :hasPreviousPage false
                       :startCursor nil :endCursor nil}}
           (get grouped u-carol)
           (get grouped "invalid")))
    (is (not (contains? grouped nil)))
    (let [next-step (adapter/plan-step pg-adapter (assoc spec :cursor cursor-a :has-previous? true))
          next-page (get (adapter/execute-step pg-adapter {} next-step parents) u-alice)]
      (is (= [{:node {:title "Alice Post 2"} :cursor (pg/encode-cursor {:v p-a2 :pk p-a2})}]
             (:edges next-page)))
      (is (false? (get-in next-page [:pageInfo :hasNextPage])))
      (is (true? (get-in next-page [:pageInfo :hasPreviousPage]))))))


(deftest ^:integration many-to-many-join-table-test
  (let [pg-adapter (pg/adapter {:pg/datasource *ds*})
        step (adapter/plan-step
               pg-adapter
               {:step/id 2
                :step/level 2
                :kind :child
                :table :tags
                :pk :id
                :pk-type :uuid
                :join {:through :post_tags
                       :parent-col :post_id
                       :child-col :tag_id
                       :child-pk :id}
                :parent-key-field :id
                :parent-key-type :uuid
                :columns [{:field :id :column :id :pg-type :uuid}
                          {:field :name :column :name :pg-type :text}]
                :sorts-spec {:name {:column :name :pg-type :text}}
                :sort {:by :name :dir :asc}
                :limit 2
                :field-max 10})
        grouped (adapter/execute-step pg-adapter {} step [{:id p-a1} {:id p-a2} {:id p-b1} {:id p-b2}])]
    (is (= ["clojure" "graphql"] (mapv :name (get grouped p-a1))))
    (is (= ["clojure"] (mapv :name (get grouped p-a2))))
    (is (= ["graphql" "postgresql"] (mapv :name (get grouped p-b1))))
    (is (= [] (get grouped p-b2)))))


(deftest ^:integration row-level-authz-and-silent-masking-test
  (let [pg-adapter (pg/adapter {:pg/datasource *ds*})
        make-step (fn [ctx]
                    (adapter/plan-step
                      pg-adapter
                      {:step/id 0
                       :step/level 0
                       :kind :root
                       :table :users
                       :pk :id
                       :pk-type :uuid
                       :row-authz [:= :tenant_id :ctx/tenant-id]
                       :ctx ctx
                       :columns [{:field :id :column :id :pg-type :uuid}
                                 {:field :name :column :name :pg-type :text}
                                 {:field :email :column :email :pg-type :text
                                  :auth [:or [:role :admin] [:self :id]]
                                  :on-deny :mask}]
                       :field-max 10}))]
    (testing "regular member in acme sees only acme rows, own email visible, others silently masked to nil"
      (let [rows (adapter/execute-step pg-adapter {}
                                       (make-step {:ctx/tenant-id "acme" :roles #{:member} :user-id u-bob})
                                       nil)]
        (is (= ["Alice" "Bob"] (mapv :name rows)))
        (is (= [nil "bob@acme.test"] (mapv :email rows)))))

    (testing "admin in acme sees all acme emails"
      (let [rows (adapter/execute-step pg-adapter {}
                                       (make-step {:ctx/tenant-id "acme" :roles #{:admin} :user-id u-alice})
                                       nil)]
        (is (= ["alice@acme.test" "bob@acme.test"] (mapv :email rows)))))))


(deftest ^:integration consistent-read-snapshot-test
  (let [pg-adapter (pg/adapter)
        step (adapter/plan-step
               pg-adapter
               {:step/id 0
                :step/level 0
                :kind :root
                :table :users
                :pk :id
                :pk-type :uuid
                :columns [{:field :id :column :id :pg-type :uuid}
                          {:field :name :column :name :pg-type :text}]
                :field-max 10})]
    (pg/with-consistent-read
      *ds*
      {:timeout-ms 5000}
      (fn [tx]
        (let [before (adapter/execute-step pg-adapter {:pg/tx tx} step nil)]
          ;; Concurrent committed write on a separate connection
          (jdbc/execute! *ds* ["UPDATE users SET name = 'Alice Modified' WHERE id = ?" u-alice])
          ;; Second read inside REPEATABLE READ snapshot still sees original value
          (let [after (adapter/execute-step pg-adapter {:pg/tx tx} step nil)]
            (is (= before after))
            (is (= "Alice" (:name (first after))))))))))


(deftest ^:integration mutation-tx-handoff-observes-uncommitted-writes-test
  (let [pg-adapter (pg/adapter)
        new-user-id (UUID/fromString "10000000-0000-0000-0000-000000000099")
        step (adapter/plan-step
               pg-adapter
               {:step/id 0
                :step/level 0
                :kind :root
                :table :users
                :pk :id
                :pk-type :uuid
                :filters-spec {:id {:column :id :op := :pg-type :uuid}}
                :filter {:id new-user-id}
                :columns [{:field :id :column :id :pg-type :uuid}
                          {:field :name :column :name :pg-type :text}]
                :cardinality :one
                :field-max 1})]
    (jdbc/with-transaction [tx *ds*]
                           (jdbc/execute! tx
                                          ["INSERT INTO users (id, name, email, tenant_id, score, metadata, roles, created_at)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                                           new-user-id "Dave" "dave@acme.test" "acme" 10.00M
                                           (types/encode-param tx :jsonb {:tier "new"})
                                           (types/encode-param tx [:array :text] ["member"])
                                           (types/encode-param tx :timestamptz "2026-03-01T00:00:00Z")])
                           ;; Post-mutation read with {:pg/tx tx} observes uncommitted row atomically
                           (let [in-tx (adapter/execute-step pg-adapter {:pg/tx tx} step nil)
                                 outside-tx (adapter/execute-step pg-adapter {:pg/datasource *ds*} step nil)]
                             (is (= {:id new-user-id :name "Dave"} in-tx))
                             (is (nil? outside-tx)))
                           (.rollback tx))))


(deftest ^:integration psql-exception-masking-test
  (try
    (pg-exec/execute-sql *ds* ["SELECT * FROM nonexistent_secret_table_xyz"])
    (is false "Expected masked database exception")
    (catch clojure.lang.ExceptionInfo e
      (is (= "Database query failed" (ex-message e)))
      (is (= {:grafir/error :db-error
              :grafir/error-kind :database
              :grafir/public? false
              :sql-state "42P01"}
             (ex-data e)))
      (is (not (str/includes? (ex-message e) "nonexistent_secret_table_xyz")))
      ;; The original SQLException stays attached for server-side observability.
      (is (instance? java.sql.SQLException (ex-cause e))))))
