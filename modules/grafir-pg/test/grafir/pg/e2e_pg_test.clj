(ns ^:integration grafir.pg.e2e-pg-test
  "Full end-to-end tests driving grafir.core/explain and grafir.core/execute
   against live PostgreSQL through grafir-pg, including multi-level LATERAL
   and many-to-many joins, row-level WHERE authz, silent CASE WHEN column
   masking, mixed Clojure batch resolvers with :requires pruning, consistent
   read snapshots, atomic mutation transaction handoff, and differential
   equivalence against an in-memory Clojure batch reference executor."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [grafir.core :as grafir]
    [grafir.pg.core :as pg]
    [next.jdbc :as jdbc])
  (:import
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

(def ^:private u-alice (UUID/fromString "11000000-0000-0000-0000-000000000001"))
(def ^:private u-bob (UUID/fromString "11000000-0000-0000-0000-000000000002"))
(def ^:private u-carol (UUID/fromString "11000000-0000-0000-0000-000000000003"))

(def ^:private p-a1 (UUID/fromString "21000000-0000-0000-0000-000000000001"))
(def ^:private p-a2 (UUID/fromString "21000000-0000-0000-0000-000000000002"))
(def ^:private p-a3 (UUID/fromString "21000000-0000-0000-0000-000000000003"))
(def ^:private p-b1 (UUID/fromString "21000000-0000-0000-0000-000000000004"))
(def ^:private p-b2 (UUID/fromString "21000000-0000-0000-0000-000000000005"))
(def ^:private p-b3 (UUID/fromString "21000000-0000-0000-0000-000000000006"))
(def ^:private p-c1 (UUID/fromString "21000000-0000-0000-0000-000000000007"))

(def ^:private t-clj (UUID/fromString "31000000-0000-0000-0000-000000000001"))
(def ^:private t-pg (UUID/fromString "31000000-0000-0000-0000-000000000002"))
(def ^:private t-gql (UUID/fromString "31000000-0000-0000-0000-000000000003"))


(def ^:private seed-users
  [{:id u-alice :name "Alice" :email "alice@acme.test" :tenant_id "acme"}
   {:id u-bob :name "Bob" :email "bob@acme.test" :tenant_id "acme"}
   {:id u-carol :name "Carol" :email "carol@other.test" :tenant_id "other"}])


(def ^:private seed-posts
  [{:id p-a1 :author_id u-alice :title "Alice Post 1" :status "published" :view_count 10}
   {:id p-a2 :author_id u-alice :title "Alice Post 2" :status "published" :view_count 20}
   {:id p-a3 :author_id u-alice :title "Alice Post 3" :status "draft" :view_count 5}
   {:id p-b1 :author_id u-bob :title "Bob Post 1" :status "published" :view_count 30}
   {:id p-b2 :author_id u-bob :title "Bob Post 2" :status "published" :view_count 40}
   {:id p-b3 :author_id u-bob :title "Bob Post 3" :status "archived" :view_count 15}
   {:id p-c1 :author_id u-carol :title "Carol Post 1" :status "published" :view_count 25}])


(def ^:private seed-tags
  [{:id t-clj :name "clojure"}
   {:id t-pg :name "postgresql"}
   {:id t-gql :name "graphql"}])


(def ^:private seed-post-tags
  [[p-a1 t-clj] [p-a1 t-pg] [p-a1 t-gql]
   [p-a2 t-clj]
   [p-b1 t-pg] [p-b1 t-gql]
   [p-b2 t-clj]
   [p-c1 t-gql]])


(defn- setup-schema!
  [ds]
  (jdbc/execute! ds ["DROP TABLE IF EXISTS post_tags, tags, posts, users CASCADE"])
  (jdbc/execute! ds ["CREATE TABLE users (
                        id uuid PRIMARY KEY,
                        name text NOT NULL,
                        email text,
                        tenant_id text NOT NULL
                      )"])
  (jdbc/execute! ds ["CREATE TABLE posts (
                        id uuid PRIMARY KEY,
                        author_id uuid NOT NULL REFERENCES users(id),
                        title text NOT NULL,
                        status text NOT NULL,
                        view_count int4 NOT NULL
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
  (with-open [conn (jdbc/get-connection ds)]
    (doseq [{:keys [id name email tenant_id]} seed-users]
      (jdbc/execute! conn
                     ["INSERT INTO users (id, name, email, tenant_id) VALUES (?, ?, ?, ?)"
                      id name email tenant_id]))
    (doseq [{:keys [id author_id title status view_count]} seed-posts]
      (jdbc/execute! conn
                     ["INSERT INTO posts (id, author_id, title, status, view_count) VALUES (?, ?, ?, ?, ?)"
                      id author_id title status (int view_count)]))
    (doseq [{:keys [id name]} seed-tags]
      (jdbc/execute! conn
                     ["INSERT INTO tags (id, name) VALUES (?, ?)" id name]))
    (doseq [[pid tid] seed-post-tags]
      (jdbc/execute! conn
                     ["INSERT INTO post_tags (post_id, tag_id) VALUES (?, ?)" pid tid]))))


(defn- with-pg-fixture
  [f]
  (let [ds (jdbc/get-datasource db-spec)]
    (setup-schema! ds)
    (binding [*ds* ds]
      (f))))


(use-fixtures :each with-pg-fixture)


(defn- format-ai-summary
  [u]
  (str "summary:" (:id u) ":" (or (:email u) "redacted")))


(defn- make-pg-schema
  [ds ai-batch-calls]
  (let [pg-adapter (pg/adapter {:pg/datasource ds})]
    (grafir/compile-schema
      {:adapters {:pg pg-adapter}
       :policies {:is-admin [:role :admin]}
       :types
       {:Tag {:kind :object
              :adapter :pg
              :pg/table :tags
              :pg/pk :id
              :pg/pk-type :uuid
              :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                       :name {:type [:non-null :String] :pg/type :text}}}

        :Post {:kind :object
               :adapter :pg
               :pg/table :posts
               :pg/pk :id
               :pg/pk-type :uuid
               :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                        :title {:type [:non-null :String] :pg/type :text}
                        :status {:type [:non-null :String] :pg/type :text}
                        :viewCount {:type [:non-null :Int]
                                    :pg/column :view_count
                                    :pg/type :int4}
                        :tags {:type [:non-null [:list [:non-null :Tag]]]
                               :max 10
                               :pg/join {:through :post_tags
                                         :parent-col :post_id
                                         :child-col :tag_id
                                         :child-pk :id}
                               :pg/parent-key :id
                               :pg/parent-key-type :uuid
                               :args {:limit {:type :Int}}}}}

        :User {:kind :object
               :adapter :pg
               :pg/table :users
               :pg/pk :id
               :pg/pk-type :uuid
               :pg/row-authz [:= :tenant_id :ctx/tenant-id]
               :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                        :name {:type [:non-null :String] :pg/type :text}
                        :email {:type :String
                                :pg/type :text
                                :auth [:or :is-admin [:self :id]]
                                :on-deny :mask}
                        :aiSummary {:type [:non-null :String]
                                    :requires [:id :email]
                                    :batch-resolve
                                    (fn [_ _ users]
                                      (when ai-batch-calls
                                        (swap! ai-batch-calls conj (mapv :id users)))
                                      (into {} (map (fn [u] [u (format-ai-summary u)])) users))}
                        :posts {:type [:non-null [:list [:non-null :Post]]]
                                :max 10
                                :pg/fk :author_id
                                :pg/parent-key :id
                                :pg/parent-key-type :uuid
                                :args {:limit {:type :Int}}}}}

        :Query {:kind :object
                :fields {:users {:type [:non-null [:list [:non-null :User]]]
                                 :max 20
                                 :adapter :pg
                                 :args {:limit {:type :Int}}}}}

        :Mutation {:kind :object
                   :fields
                   {:createUserWithPost
                    {:type [:non-null :User]
                     :auth :allow
                     :args {:userId {:type [:non-null :ID]}
                            :name {:type [:non-null :String]}
                            :email {:type :String}
                            :postId {:type [:non-null :ID]}
                            :postTitle {:type [:non-null :String]}}
                     :resolve
                     (fn [ctx {:keys [userId name email postId postTitle]} _]
                       (let [tx (:write-tx ctx)
                             uid (UUID/fromString (str userId))
                             pid (UUID/fromString (str postId))
                             tenant (or (:ctx/tenant-id ctx) "acme")]
                         (jdbc/execute! tx
                                        ["INSERT INTO users (id, name, email, tenant_id) VALUES (?, ?, ?, ?)"
                                         uid name email tenant])
                         (jdbc/execute! tx
                                        ["INSERT INTO posts (id, author_id, title, status, view_count) VALUES (?, ?, ?, ?, ?)"
                                         pid uid postTitle "published" (int 1)])
                         {:grafir/value {:id uid
                                         :name name
                                         :email email}
                          :grafir/ctx-updates {:pg/tx tx}}))}}}}})))


(defn- make-in-memory-schema
  "Reference Clojure batch schema over the exact same dataset, enforcing the
   same row-level tenant filter, silent email masking, per-parent Top-N,
   many-to-many join, and :aiSummary batch resolver."
  []
  (let [tags-by-id (into {} (map (juxt :id identity)) seed-tags)]
    (grafir/compile-schema
      {:policies {:is-admin [:role :admin]}
       :types
       {:Tag {:kind :object
              :fields {:id {:type [:non-null :ID]}
                       :name {:type [:non-null :String]}}}

        :Post {:kind :object
               :fields {:id {:type [:non-null :ID]}
                        :title {:type [:non-null :String]}
                        :status {:type [:non-null :String]}
                        :viewCount {:type [:non-null :Int]
                                    :resolve (fn [_ _ p] (:view_count p))}
                        :tags {:type [:non-null [:list [:non-null :Tag]]]
                               :max 10
                               :args {:limit {:type :Int}}
                               :batch-resolve
                               (fn [_ {:keys [limit]} posts]
                                 (let [lim (or limit 10)]
                                   (into {}
                                         (map (fn [p]
                                                (let [tids (keep (fn [[pid tid]]
                                                                   (when (= pid (:id p)) tid))
                                                                 seed-post-tags)
                                                      ts (->> tids
                                                              (map #(get tags-by-id %))
                                                              (sort-by #(str (:id %)))
                                                              (take lim)
                                                              vec)]
                                                  [p ts])))
                                         posts)))}}}

        :User {:kind :object
               :fields {:id {:type [:non-null :ID]}
                        :name {:type [:non-null :String]}
                        :email {:type :String
                                :auth [:or :is-admin [:self :id]]
                                :on-deny :mask}
                        :aiSummary {:type [:non-null :String]
                                    :requires [:id :email]
                                    :batch-resolve
                                    (fn [ctx _ users]
                                      (let [admin? (contains? (:roles ctx) :admin)
                                            self-id (:user-id ctx)]
                                        (into {}
                                              (map (fn [u]
                                                     (let [visible-email (when (or admin? (= self-id (:id u)))
                                                                           (:email u))]
                                                       [u (format-ai-summary (assoc u :email visible-email))])))
                                              users)))}
                        :posts {:type [:non-null [:list [:non-null :Post]]]
                                :max 10
                                :args {:limit {:type :Int}}
                                :batch-resolve
                                (fn [_ {:keys [limit]} users]
                                  (let [lim (or limit 10)]
                                    (into {}
                                          (map (fn [u]
                                                 (let [ps (->> seed-posts
                                                               (filter #(= (:author_id %) (:id u)))
                                                               (sort-by #(str (:id %)))
                                                               (take lim)
                                                               vec)]
                                                   [u ps])))
                                          users)))}}}

        :Query {:kind :object
                :fields {:users {:type [:non-null [:list [:non-null :User]]]
                                 :max 20
                                 :args {:limit {:type :Int}}
                                 :resolve
                                 (fn [ctx {:keys [limit]} _]
                                   (let [tenant (:ctx/tenant-id ctx)
                                         lim (or limit 20)]
                                     (->> seed-users
                                          (filter #(= (:tenant_id %) tenant))
                                          (sort-by #(str (:id %)))
                                          (take lim)
                                          vec)))}}}}})))


(deftest ^:integration multi-level-lateral-join-authz-and-requires-pruning-test
  (let [ai-batch-calls (atom [])
        schema (make-pg-schema *ds* ai-batch-calls)
        ctx {:ctx/tenant-id "acme"
             :roles #{:member}
             :user-id u-bob}
        ;; Note: :id and :email are intentionally NOT selected on User so we verify
        ;; that :aiSummary's :requires [:id :email] fetches them internally via SQL
        ;; (with CASE WHEN masking on email) and prunes them in the Verified Kernel!
        query "{ users { name aiSummary posts(limit: 2) { title tags(limit: 2) { name } } } }"
        plan (grafir/explain schema query {:ctx ctx})
        steps (:plan/steps plan)]

    (testing "explain emits root SELECT + LATERAL posts + M2M tags + aiSummary batch-resolve"
      (is (= 4 (count steps)))
      (let [root-sql (first (:pg/sql (first steps)))
            posts-step (first (filter #(= :posts (:step/field %)) steps))
            tags-step (first (filter #(= :tags (:step/field %)) steps))
            ai-step (first (filter #(= :aiSummary (:step/field %)) steps))]
        (is (str/includes? root-sql "\"users\""))
        (is (str/includes? root-sql "CASE WHEN"))
        (is (str/includes? root-sql "\"tenant_id\""))
        (is (= :pg/batch-select (:step/kind posts-step)))
        (is (str/includes? (first (:pg/sql posts-step)) "LATERAL"))
        (is (= :pg/batch-select (:step/kind tags-step)))
        (is (str/includes? (first (:pg/sql tags-step)) "\"post_tags\""))
        (is (= :batch-resolve (:step/kind ai-step)))))

    (testing "execute shapes multi-level live PG results and prunes :requires helper fields"
      (let [res (grafir/execute schema plan {:ctx ctx})
            users (get-in res [:data :users])]
        (is (nil? (:errors res)))
        ;; Only acme users returned (Carol in 'other' filtered by SQL WHERE)
        (is (= ["Alice" "Bob"] (mapv :name users)))
        ;; Internal :requires [:id :email] are completely pruned by Verified Kernel
        (is (every? #(= #{:name :aiSummary :posts} (set (keys %))) users))
        ;; Bob sees his own email in aiSummary; Alice's email was silently masked to NULL in SQL
        (is (= [(str "summary:" u-alice ":redacted")
                (str "summary:" u-bob ":bob@acme.test")]
               (mapv :aiSummary users)))
        ;; Batch resolver invoked exactly once for all users at level 1
        (is (= 1 (count @ai-batch-calls)))
        (is (= [u-alice u-bob] (first @ai-batch-calls)))
        ;; Per-parent Top-2 LATERAL posts (2 for Alice + 2 for Bob = 4 total)
        (is (= ["Alice Post 1" "Alice Post 2"] (mapv :title (:posts (first users)))))
        (is (= ["Bob Post 1" "Bob Post 2"] (mapv :title (:posts (second users)))))
        ;; Many-to-many join tags (Top-2 per post ordered by tag pk)
        (is (= ["clojure" "postgresql"]
               (mapv :name (:tags (first (:posts (first users)))))))
        (is (= ["clojure"]
               (mapv :name (:tags (second (:posts (first users)))))))
        (is (= ["postgresql" "graphql"]
               (mapv :name (:tags (first (:posts (second users)))))))
        (is (= ["clojure"]
               (mapv :name (:tags (second (:posts (second users)))))))))))


(deftest ^:integration consistent-read-snapshot-via-execute-test
  (let [schema (make-pg-schema *ds* nil)
        ctx {:ctx/tenant-id "acme" :roles #{:admin} :user-id u-alice}
        query "{ users { id name email posts(limit: 2) { id title } } }"]
    (pg/with-consistent-read
      *ds*
      {:timeout-ms 5000}
      (fn [tx]
        (let [before (grafir/execute schema query {:ctx ctx
                                                   :adapter-ctx {:pg/tx tx}})]
          ;; Concurrent committed write outside the REPEATABLE READ snapshot
          (jdbc/execute! *ds* ["UPDATE users SET name = 'Alice Mutated' WHERE id = ?" u-alice])
          (let [after (grafir/execute schema query {:ctx ctx
                                                    :adapter-ctx {:pg/tx tx}})]
            (is (nil? (:errors before)))
            (is (= before after))
            (is (= "Alice" (get-in after [:data :users 0 :name])))))))))


(deftest ^:integration mutation-tx-handoff-post-mutation-selection-test
  (let [schema (make-pg-schema *ds* nil)
        new-uid (UUID/fromString "11000000-0000-0000-0000-000000000099")
        new-pid (UUID/fromString "21000000-0000-0000-0000-000000000099")
        mutation "mutation Create($uid: ID!, $name: String!, $email: String, $pid: ID!, $title: String!) {
                    createUserWithPost(userId: $uid, name: $name, email: $email, postId: $pid, postTitle: $title) {
                      id
                      name
                      email
                      posts(limit: 5) {
                        id
                        title
                        status
                        viewCount
                      }
                    }
                  }"
        vars {"uid" (str new-uid)
              "name" "Dave"
              "email" "dave@acme.test"
              "pid" (str new-pid)
              "title" "Dave Uncommitted Post"}]
    (jdbc/with-transaction [tx *ds*]
                           (let [res (grafir/execute schema mutation
                                                     {:variables vars
                                                      :ctx {:write-tx tx
                                                            :ctx/tenant-id "acme"
                                                            :roles #{:admin}
                                                            :user-id new-uid}})
                                 ;; Concurrent read on *ds* outside tx must NOT see uncommitted rows
                                 outside (grafir/execute schema "{ users { id name } }"
                                                         {:ctx {:ctx/tenant-id "acme"
                                                                :roles #{:admin}
                                                                :user-id u-alice}})]
                             (is (nil? (:errors res)))
                             (is (= {:data
                                     {:createUserWithPost
                                      {:id (str new-uid)
                                       :name "Dave"
                                       :email "dave@acme.test"
                                       :posts [{:id (str new-pid)
                                                :title "Dave Uncommitted Post"
                                                :status "published"
                                                :viewCount 1}]}}}
                                    res))
                             (is (= #{"Alice" "Bob"}
                                    (set (map :name (get-in outside [:data :users])))))
                             (.rollback tx)))))


(deftest ^:integration differential-pg-vs-in-memory-batch-executor-test
  (let [pg-schema (make-pg-schema *ds* nil)
        mem-schema (make-in-memory-schema)
        scenarios [{:label "acme member (self email visible, other masked, Top-2 posts & tags)"
                    :ctx {:ctx/tenant-id "acme" :roles #{:member} :user-id u-bob}
                    :query "{ users { id name email aiSummary posts(limit: 2) { id title status viewCount tags(limit: 2) { id name } } } }"}
                   {:label "acme admin (all emails visible, Top-3 posts & tags)"
                    :ctx {:ctx/tenant-id "acme" :roles #{:admin} :user-id u-alice}
                    :query "{ users { id name email aiSummary posts(limit: 3) { id title tags(limit: 3) { id name } } } }"}
                   {:label "other tenant isolation (only Carol visible)"
                    :ctx {:ctx/tenant-id "other" :roles #{:member} :user-id u-carol}
                    :query "{ users { id name email aiSummary posts(limit: 5) { id title tags(limit: 5) { id name } } } }"}
                   {:label "requires-only query without selecting id or email"
                    :ctx {:ctx/tenant-id "acme" :roles #{:member} :user-id u-alice}
                    :query "{ users(limit: 2) { name aiSummary posts(limit: 1) { title tags(limit: 1) { name } } } }"}]]
    (doseq [{:keys [label ctx query]} scenarios]
      (testing label
        (let [pg-res (grafir/execute pg-schema query {:ctx ctx})
              mem-res (grafir/execute mem-schema query {:ctx ctx})]
          (is (nil? (:errors pg-res)))
          (is (= mem-res pg-res)))))))


(deftest ^:integration analyze-counts-data-statements
  (let [schema (make-pg-schema *ds* nil)
        query "{ users { name posts(limit: 2) { title tags(limit: 2) { name } } } }"
        ctx {:ctx/tenant-id "acme" :roles #{:member} :user-id u-bob}
        plan (grafir/explain schema query {:ctx ctx})
        active (grafir/analyze schema plan {:ctx ctx :timeout-ms 10000})
        empty-result (grafir/analyze schema plan {:ctx (assoc ctx :ctx/tenant-id "empty")})]
    (is (nil? (get-in active [:response :errors])))
    (is (= 2 (count (get-in active [:response :data :users]))))
    (is (= [1 1 1] (mapv :statements (:steps active))))
    (is (= {:data {:users []}} (:response empty-result)))
    (is (= [1 0 0] (mapv :statements (:steps empty-result))))))


(deftest ^:integration rollback-preserves-only-successfully-shaped-business-results
  (let [schema (grafir/compile-schema
                 {:types
                  {:Query {:fields {:ping {:type :Boolean :resolve (constantly true)}}}
                   :User {:fields {:name {:type :String}}}
                   :Conflict {:fields {:message {:type [:non-null :String]}
                                       :missing {:type [:non-null :String]}}}
                   :Mutation
                   {:fields {:rename
                             {:type :User :errors [:Conflict] :auth :allow
                              :resolve (fn [{:keys [tx]} _ _]
                                         (jdbc/execute! tx ["UPDATE users SET name = 'changed' WHERE id = ?" u-alice])
                                         (grafir/business-error :Conflict {:message "Already taken"}
                                                                {:rollback? true}))}}}}})
        opts {:wrap-mutation (fn [_ _ thunk] (jdbc/with-transaction [tx *ds*] (thunk {:tx tx})))}
        run (fn [field]
              (grafir/execute schema (str "mutation { a:rename { ... on Conflict { " field " } } }") opts))
        alice #(get (jdbc/execute-one! *ds* ["SELECT name FROM users WHERE id = ?" u-alice]) :users/name)]
    (is (= {:data {:a {:message "Already taken"}}} (run "message")))
    (is (= "Alice" (alice)))
    (let [res (run "lost:missing")]
      (is (= {:a nil} (:data res)))
      (is (= [["a" "lost"]] (mapv :path (:errors res)))))
    (is (= "Alice" (alice)))))
