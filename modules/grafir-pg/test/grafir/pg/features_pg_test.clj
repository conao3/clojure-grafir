(ns ^:integration grafir.pg.features-pg-test
  "Live PostgreSQL tests for :pg/args, unexposed :pg/columns, practical PG
   types and output alignment, GraphQL enum sorting, NULL-safe keyset
   connections, SQL authorization parity, consistent read snapshots,
   post-mutation raw row decoding, scoped statement timeouts, and database
   error cause reporting."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [grafir.core :as grafir]
    [grafir.pg.core :as pg]
    [grafir.pg.exec :as pg-exec]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs])
  (:import
    (java.time
      Instant)
    (java.util
      UUID)
    (org.postgresql.util
      PGobject)))


(set! *warn-on-reflection* true)


(def ^:private db-spec
  {:dbtype "postgresql"
   :host (or (System/getenv "GRAFIR_PG_HOST") "127.0.0.1")
   :port (Integer/parseInt (or (System/getenv "GRAFIR_PG_PORT") "5432"))
   :dbname (or (System/getenv "GRAFIR_PG_DB") "grafir_test")
   :user (or (System/getenv "GRAFIR_PG_USER") "postgres")
   :password (or (System/getenv "GRAFIR_PG_PASSWORD") "")})


(def ^:private ^:dynamic *ds* nil)

(def ^:private org-a (UUID/fromString "0a000000-0000-0000-0000-000000000001"))
(def ^:private org-b (UUID/fromString "0a000000-0000-0000-0000-000000000002"))

(def ^:private a-alice (UUID/fromString "a0000000-0000-0000-0000-000000000001"))
(def ^:private a-bob (UUID/fromString "a0000000-0000-0000-0000-000000000002"))
(def ^:private a-carol (UUID/fromString "a0000000-0000-0000-0000-000000000003"))
(def ^:private a-dave (UUID/fromString "a0000000-0000-0000-0000-000000000004"))


(defn- article-id
  [n]
  (UUID/fromString (format "b0000000-0000-0000-0000-%012d" n)))


;; [n author rating view-count]
(def ^:private seed-articles
  [[1 a-alice 5 3000000000]
   [2 a-alice nil 10]
   [3 a-alice 3 20]
   [4 a-bob nil 30]
   [5 a-bob 5 40]
   [6 a-bob 1 50]
   [7 a-alice nil 60]])


(defn- setup!
  [ds]
  (jdbc/execute! ds ["CREATE EXTENSION IF NOT EXISTS citext"])
  (jdbc/execute! ds ["DROP TABLE IF EXISTS f_articles, f_authors CASCADE"])
  (jdbc/execute! ds ["CREATE TABLE f_authors (
                        id uuid PRIMARY KEY,
                        name text NOT NULL,
                        email citext,
                        org_id uuid NOT NULL,
                        deleted_at timestamptz
                      )"])
  (jdbc/execute! ds ["CREATE TABLE f_articles (
                        id uuid PRIMARY KEY,
                        author_id uuid NOT NULL REFERENCES f_authors(id),
                        title text NOT NULL,
                        view_count int8 NOT NULL,
                        rating int4,
                        published_on date NOT NULL,
                        created_at timestamptz NOT NULL,
                        meta jsonb NOT NULL,
                        score float4 NOT NULL,
                        priority int2 NOT NULL,
                        client_ip inet NOT NULL,
                        mac macaddr NOT NULL
                      )"])
  (with-open [conn (jdbc/get-connection ds)]
    (doseq [[id nm email org deleted] [[a-alice "Alice" "Alice@Acme.test" org-a nil]
                                       [a-bob "Bob" "bob@acme.test" org-a nil]
                                       [a-carol "Carol" "carol@other.test" org-b nil]
                                       [a-dave "Dave" "dave@acme.test" org-a "2026-01-01T00:00:00Z"]]]
      (jdbc/execute! conn ["INSERT INTO f_authors (id, name, email, org_id, deleted_at)
                            VALUES (?, ?, ?, ?, ?::timestamptz)"
                           id nm email org deleted]))
    (doseq [[n author rating views] seed-articles]
      (jdbc/execute! conn ["INSERT INTO f_articles
                              (id, author_id, title, view_count, rating, published_on, created_at,
                               meta, score, priority, client_ip, mac)
                            VALUES (?, ?, ?, ?, ?, '2026-05-01', '2026-05-01T10:00:00Z',
                                    '{\"tier\":\"gold\",\"n\":1}', 1.5, 2, '10.0.0.1', '08:00:2b:01:02:03')"
                           (article-id n) author (str "A" n) (long views)
                           (when rating (int rating))]))))


(use-fixtures :each (fn [f]
                      (let [ds (jdbc/get-datasource db-spec)]
                        (setup! ds)
                        (binding [*ds* ds]
                          (f)))))


(def ^:private macaddr-mapper
  {:macaddr {:sql "macaddr"
             :encode (fn [v] (doto (PGobject.) (.setType "macaddr") (.setValue (str v))))
             :decode (fn [v] (str/upper-case (if (instance? PGobject v) (.getValue ^PGobject v) (str v))))}})


(defn- make-schema
  ([ds]
   (make-schema ds {}))
  ([ds adapter-opts]
   (grafir/compile-schema
     {:adapters {:pg (pg/adapter (merge {:pg/datasource ds :type-mappers macaddr-mapper} adapter-opts))}
      :scalars {:DateTime {:parse-literal (fn [n] (:value n))
                           :parse-value identity
                           :serialize (fn [^Instant v] (str "dt:" v))}
                :JSON {:parse-literal (fn [n] (:value n))
                       :parse-value identity
                       :serialize identity}}
      :policies {:operator [:role :operator]}
      :types
      {:SortDir {:kind :enum :values [:ASC :DESC]}
       :ArticleSortField {:kind :enum :values [:RATING :TITLE]}
       :ArticleSort {:kind :input-object
                     :fields {:by {:type [:non-null :ArticleSortField]}
                              :dir {:type :SortDir}}}
       :AuthorFilter {:kind :input-object
                      :fields {:email {:type :String}}}
       :ArticleFilter {:kind :input-object
                       :fields {:publishedOn {:type :String}
                                :clientIp {:type :String}
                                :priority {:type :Int}
                                :minScore {:type :Float}}}
       :Author {:kind :object
                :adapter :pg
                :pg/table :f_authors
                :pg/pk-type :uuid
                :pg/columns {:org_id :uuid :deleted_at :timestamptz}
                :pg/row-authz [:and [:authenticated] [:in :org_id :ctx/org-ids] [:is-null :deleted_at]]
                :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                         :name {:type [:non-null :String] :pg/type :text}
                         :email {:type :String :pg/type :citext :auth :operator :on-deny :mask}
                         :orgLabel {:type :String
                                    :requires [:org_id]
                                    :resolve (fn [_ _ a] (str "org:" (:org_id a)))}
                         :articles {:type [:non-null [:list [:non-null :Article]]]
                                    :max 10
                                    :pg/fk :author_id
                                    :pg/parent-key :id}
                         :articleConnection {:type [:non-null :ArticleConnection]
                                             :pg/fk :author_id
                                             :pg/parent-key :id
                                             :pg/connection? true
                                             :args {:first {:type :Int}
                                                    :sort {:type :ArticleSort}}
                                             :pg/sorts {:rating {:column :rating}}}}}
       :Article {:kind :object
                 :adapter :pg
                 :pg/table :f_articles
                 :pg/pk-type :uuid
                 :pg/columns {:author_id :uuid}
                 :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                          :title {:type [:non-null :String] :pg/type :text}
                          :viewCount {:type [:non-null :String] :pg/column :view_count :pg/type :int8}
                          :viewCountId {:type [:non-null :ID] :pg/column :view_count :pg/type :int8}
                          :rating {:type :Int :pg/type :int4}
                          :publishedOn {:type :String :pg/column :published_on :pg/type :date}
                          :createdAt {:type :String :pg/column :created_at :pg/type :timestamptz}
                          :createdAtTyped {:type :DateTime :pg/column :created_at :pg/type :timestamptz}
                          :meta {:type :String :pg/type :jsonb}
                          :metaJson {:type :JSON :pg/column :meta :pg/type :jsonb}
                          :score {:type :Float :pg/type :float4}
                          :priority {:type :Int :pg/type :int2}
                          :clientIp {:type :String :pg/column :client_ip :pg/type :inet}
                          :mac {:type :String :pg/type :macaddr}
                          :author {:type :Author :pg/fk :id :pg/parent-key :author_id}}}
       :ArticleEdge {:kind :object
                     :fields {:node {:type [:non-null :Article]}
                              :cursor {:type [:non-null :String]}}}
       :PageInfo {:kind :object
                  :fields {:hasNextPage {:type [:non-null :Boolean]}
                           :hasPreviousPage {:type [:non-null :Boolean]}
                           :startCursor {:type :String}
                           :endCursor {:type :String}}}
       :ArticleConnection {:kind :object
                           :fields {:edges {:type [:non-null [:list [:non-null :ArticleEdge]]] :max 10}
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
                        :authors {:type [:non-null [:list [:non-null :Author]]]
                                  :adapter :pg
                                  :max 20
                                  :args {:filter {:type :AuthorFilter}}
                                  :pg/filters {:email {:column :email :op :=}}}
                        :articles {:type [:non-null [:list [:non-null :Article]]]
                                   :adapter :pg
                                   :max 20
                                   :args {:sort {:type :ArticleSort}
                                          :filter {:type :ArticleFilter}}
                                   :pg/filters {:publishedOn {:column :published_on :op :=}
                                                :clientIp {:column :client_ip :op :=}
                                                :priority {:column :priority :op :=}
                                                :minScore {:column :score :op :>=}}
                                   :pg/sorts {:rating {:column :rating}
                                              :title {:column :title}}}
                        :articleConnection {:type [:non-null :ArticleConnection]
                                            :adapter :pg
                                            :pg/connection? true
                                            :args {:first {:type :Int}
                                                   :after {:type :String}
                                                   :sort {:type :ArticleSort}}
                                            :pg/sorts {:rating {:column :rating}
                                                       :title {:column :title}}}}}
       :Mutation {:kind :object
                  :fields {:createArticle
                           {:type [:non-null :Article]
                            :auth :allow
                            :args {:title {:type [:non-null :String]}}
                            :resolve
                            (fn [ctx {:keys [title]} _]
                              (let [tx (:write-tx ctx)
                                    row (jdbc/execute-one!
                                          tx
                                          ["INSERT INTO f_articles
                                              (id, author_id, title, view_count, rating, published_on, created_at,
                                               meta, score, priority, client_ip, mac)
                                            VALUES (?, ?, ?, 4000000000, NULL, '2026-06-01', '2026-06-01T00:00:00Z',
                                                    '{\"new\":true}', 2.5, 7, '192.168.0.9', '0a:0b:0c:0d:0e:0f')
                                            RETURNING *"
                                           (article-id 99) a-alice title]
                                          {:builder-fn rs/as-unqualified-maps})]
                                {:grafir/value row
                                 :grafir/ctx-updates {:pg/tx tx}}))}}}}})))


(def ^:private operator-ctx
  {:user-id "op" :roles #{:operator} :org-ids #{org-a org-b}})


(def ^:private member-ctx
  {:user-id "m" :roles #{:member} :org-ids [org-a]})


(deftest ^:integration pg-args-and-unexposed-columns-test
  (let [s (make-schema *ds*)]
    (testing ":pg/args maps author(id:) to a WHERE predicate"
      (let [res (grafir/execute s "query($id: ID!) { author(id: $id) { id name } }"
                                {:ctx member-ctx :variables {"id" (str a-bob)}})]
        (is (= {:data {:author {:id (str a-bob) :name "Bob"}}} res))))

    (testing "a null or omitted optional to-one argument matches nothing instead of the first row"
      (is (= {:data {:authorByEmail nil}}
             (grafir/execute s "{ authorByEmail(email: null) { name } }" {:ctx operator-ctx})))
      (is (= {:data {:authorByEmail nil}}
             (grafir/execute s "{ authorByEmail { name } }" {:ctx operator-ctx}))))

    (testing ":requires on an unexposed column hands the column to the resolver"
      (is (= {:data {:author {:orgLabel (str "org:" org-a)}}}
             (grafir/execute s "query($id: ID!) { author(id: $id) { orgLabel } }"
                             {:ctx member-ctx :variables {"id" (str a-bob)}}))))

    (testing "citext argument matching is case-insensitive"
      (is (= {:data {:authorByEmail {:name "Alice" :email "Alice@Acme.test"}}}
             (grafir/execute s "{ authorByEmail(email: \"alice@ACME.test\") { name email } }"
                             {:ctx operator-ctx}))))

    (testing "belongs-to through an unexposed FK column, pruned from the response"
      (let [res (grafir/execute s "{ articles { title author { name } } }" {:ctx member-ctx})
            articles (get-in res [:data :articles])]
        (is (nil? (:errors res)))
        (is (= 7 (count articles)))
        (is (every? #(= #{:title :author} (set (keys %))) articles))
        (is (= {"A1" "Alice" "A4" "Bob"}
               (select-keys (into {} (map (juxt :title (comp :name :author))) articles) ["A1" "A4"])))))))


(deftest ^:integration sql-authorization-parity-live-test
  (let [s (make-schema *ds*)
        names (fn [ctx]
                (mapv :name (get-in (grafir/execute s "{ authors { name } }" {:ctx ctx}) [:data :authors])))]
    (testing "[:in :org_id :ctx/org-ids] with = ANY and [:is-null :deleted_at]"
      (is (= ["Alice" "Bob"] (names member-ctx)))
      (is (= ["Alice" "Bob" "Carol"] (names operator-ctx))))
    (testing "[:authenticated] and empty membership fail closed"
      (is (= [] (names {:org-ids [org-a]})))
      (is (= [] (names {:user-id "m" :org-ids []})))
      (is (= [] (names {:user-id "m"}))))
    (testing "an operator may filter by the masked email column, a member may not"
      (is (= {:data {:authors [{:name "Bob" :email "bob@acme.test"}]}}
             (grafir/execute s "{ authors(filter: {email: \"BOB@acme.test\"}) { name email } }"
                             {:ctx operator-ctx})))
      (let [res (grafir/execute s "{ authors(filter: {email: \"bob@acme.test\"}) { name } }"
                                {:ctx member-ctx})]
        (is (nil? (:data res)))
        (is (re-find #"masked column" (get-in res [:errors 0 :message])))))
    (testing "the mask still hides values from members"
      (is (= [nil nil] (mapv :email (get-in (grafir/execute s "{ authors { email } }" {:ctx member-ctx})
                                            [:data :authors])))))))


(deftest ^:integration camel-case-row-authz-live-test
  (let [s (grafir/compile-schema
            {:adapters {:pg (pg/adapter {:pg/datasource *ds*})}
             :types {:Author {:kind :object
                              :adapter :pg
                              :pg/table :f_authors
                              :pg/pk-type :uuid
                              :pg/row-authz [:= :orgId :ctx/org-id]
                              :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                                       :name {:type [:non-null :String] :pg/type :text}
                                       :orgId {:type :ID :pg/column :org_id :pg/type :uuid}}}
                     :Query {:kind :object
                             :fields {:authors {:type [:list :Author] :adapter :pg}}}}})]
    (is (= {:data {:authors [{:name "Carol"}]}}
           (grafir/execute s "{ authors { name } }" {:ctx {:org-id (str org-b)}})))
    (is (= {:data {:authors []}}
           (grafir/execute s "{ authors { name } }" {:ctx {}})))))


(deftest ^:integration practical-type-parameters-live-test
  (let [s (make-schema *ds*)
        titles (fn [f]
                 (let [res (grafir/execute s (str "{ articles(filter: " f ") { title } }") {:ctx member-ctx})]
                   (is (nil? (:errors res)) (pr-str res))
                   (count (get-in res [:data :articles]))))]
    (is (= 7 (titles "{publishedOn: \"2026-05-01\", clientIp: \"10.0.0.1\", priority: 2, minScore: 1.5}")))
    (is (= 0 (titles "{publishedOn: \"2026-05-02\"}")))
    (is (= 0 (titles "{clientIp: \"10.0.0.2\"}")))
    (is (= 0 (titles "{priority: 3}")))
    (is (= 0 (titles "{minScore: 1.6}")))))


(deftest ^:integration practical-types-live-test
  (let [s (make-schema *ds*)
        res (grafir/execute s "{ articles(sort: {by: TITLE}) { title viewCount viewCountId publishedOn createdAt createdAtTyped meta metaJson score priority clientIp mac } }"
                            {:ctx member-ctx})
        a1 (first (get-in res [:data :articles]))]
    (is (nil? (:errors res)))
    (is (= {:title "A1"
            :viewCount "3000000000"
            :viewCountId "3000000000"
            :publishedOn "2026-05-01"
            :createdAt "2026-05-01T10:00:00Z"
            :createdAtTyped "dt:2026-05-01T10:00:00Z"
            ;; jsonb normalizes key order
            :meta "{\"n\":1,\"tier\":\"gold\"}"
            :metaJson {:tier "gold" :n 1}
            :score 1.5
            :priority 2
            :clientIp "10.0.0.1"
            :mac "08:00:2B:01:02:03"}
           a1))))


(defn- expected-order
  [dir]
  (let [rated (filter #(some? (nth % 2)) seed-articles)
        unrated (filter #(nil? (nth % 2)) seed-articles)
        by-rating (sort-by (juxt #(if (= :desc dir) (- (long (nth % 2))) (nth % 2))
                                 #(str (article-id (first %))))
                           rated)]
    (mapv #(str "A" (first %))
          (concat by-rating (sort-by #(str (article-id (first %))) unrated)))))


(defn- traverse
  [s sort-literal page-size]
  (loop [after nil
         pages []]
    (let [q (str "query($after: String) { articleConnection(first: " page-size
                 (when sort-literal (str ", sort: " sort-literal))
                 ", after: $after) { edges { cursor node { title author { name } } }"
                 " pageInfo { hasNextPage hasPreviousPage startCursor endCursor } } }")
          res (grafir/execute s q {:ctx member-ctx :variables {"after" after}})
          conn (get-in res [:data :articleConnection])
          pages (conj pages conn)]
      (is (nil? (:errors res)) (pr-str res))
      (if (and (get-in conn [:pageInfo :hasNextPage]) (< (count pages) 10))
        (recur (get-in conn [:pageInfo :endCursor]) pages)
        pages))))


(deftest ^:integration connection-and-nullable-cursor-live-test
  (let [s (make-schema *ds*)]
    (doseq [[label sort-literal expected] [["default pk order" nil (mapv #(str "A" %) (range 1 8))]
                                           ["rating ASC with NULLs" "{by: RATING, dir: ASC}" (expected-order :asc)]
                                           ["rating DESC with NULLs" "{by: RATING, dir: DESC}" (expected-order :desc)]]]
      (testing label
        (let [pages (traverse s sort-literal 2)
              titles (vec (mapcat (fn [c] (map (comp :title :node) (:edges c))) pages))]
          (is (= expected titles))
          (is (= 4 (count pages)))
          (is (= [true true true false] (mapv (comp :hasNextPage :pageInfo) pages)))
          (is (= [false true true true] (mapv (comp :hasPreviousPage :pageInfo) pages)))
          (is (every? #(= (:endCursor (:pageInfo %)) (:cursor (peek (:edges %)))) pages))
          (is (every? #(some? (get-in % [:node :author :name])) (mapcat :edges pages))))))))


(deftest ^:integration nested-connections-shape-both-cursor-projections-test
  (let [s (make-schema *ds*)
        result (grafir/execute s "{ authors { name
                                   byId: articleConnection(first: 2) {
                                     edges { cursor node { title } }
                                     pageInfo { hasNextPage }
                                   }
                                   byRating: articleConnection(first: 3, sort: {by: RATING}) {
                                     edges { cursor node { title } }
                                     pageInfo { hasNextPage }
                                   }
                                 } }" {:ctx member-ctx})
        authors (get-in result [:data :authors])]
    (is (nil? (:errors result)) (pr-str result))
    (is (= ["Alice" "Bob"] (mapv :name authors)))
    (is (= [["A1" "A2"] ["A4" "A5"]]
           (mapv #(mapv (comp :title :node) (get-in % [:byId :edges])) authors)))
    (is (= [true true] (mapv #(get-in % [:byId :pageInfo :hasNextPage]) authors)))
    (is (= {:v (str (article-id 1)) :pk (str (article-id 1))}
           (some-> (get-in authors [0 :byId :edges 0 :cursor]) pg/decode-cursor)))
    (is (= [["A3" "A1" "A2"] ["A6" "A5" "A4"]]
           (mapv #(mapv (comp :title :node) (get-in % [:byRating :edges])) authors)))
    (is (= [true false] (mapv #(get-in % [:byRating :pageInfo :hasNextPage]) authors)))
    (is (= {:v nil :pk (str (article-id 2))}
           (some-> (get-in authors [0 :byRating :edges 2 :cursor]) pg/decode-cursor)))))


(deftest ^:integration consistent-read-snapshot-live-test
  (let [query "{ authors { name articles { title } } }"
        bump! (fn [suffix]
                (let [done? (atom false)]
                  (fn [{:keys [event step-id]}]
                    (when (and (= :step event) (= 0 step-id) (not @done?))
                      (reset! done? true)
                      (jdbc/execute! *ds* ["UPDATE f_articles SET title = title || ?" suffix])))))
        titles (fn [res] (set (mapcat #(map :title (:articles %)) (get-in res [:data :authors]))))]
    (testing ":pg/consistent-read? true reads every level from one snapshot"
      (let [s (make-schema *ds* {:pg/consistent-read? true})
            res (grafir/execute s query {:ctx member-ctx :on-event (bump! "-v1") :timeout-ms 5000})]
        (is (nil? (:errors res)))
        (is (contains? (titles res) "A1"))))
    (testing "without it the child level observes the concurrent commit"
      (let [s (make-schema *ds* {:pg/consistent-read? true})
            res (grafir/execute s query {:ctx member-ctx
                                         :adapter-ctx {:pg/consistent-read? false}
                                         :on-event (bump! "-v2")})]
        (is (nil? (:errors res)))
        (is (contains? (titles res) "A1-v1-v2"))))))


(deftest ^:integration post-mutation-returning-row-live-test
  (let [s (make-schema *ds*)]
    (jdbc/with-transaction [tx *ds*]
                           (let [res (grafir/execute s "mutation { createArticle(title: \"New\") { id title viewCount createdAt createdAtTyped meta metaJson clientIp mac priority score author { name } } }"
                                                     {:ctx (assoc member-ctx :write-tx tx)
                                                      :timeout-ms 5000})]
                             (is (= {:data {:createArticle {:id (str (article-id 99))
                                                            :title "New"
                                                            :viewCount "4000000000"
                                                            :createdAt "2026-06-01T00:00:00Z"
                                                            :createdAtTyped "dt:2026-06-01T00:00:00Z"
                                                            :meta "{\"new\":true}"
                                                            :metaJson {:new true}
                                                            :clientIp "192.168.0.9"
                                                            :mac "0A:0B:0C:0D:0E:0F"
                                                            :priority 7
                                                            :score 2.5
                                                            :author {:name "Alice"}}}}
                                    res))
                             (testing "the request timeout does not leak into the caller's transaction"
                               (is (= "0" (:statement_timeout
                                            (jdbc/execute-one! tx ["SHOW statement_timeout"]
                                                               {:builder-fn rs/as-unqualified-maps})))))
                             (.rollback tx)))))


(deftest ^:integration db-error-cause-reported-but-masked-test
  (let [s (grafir/compile-schema
            {:adapters {:pg (pg/adapter {:pg/datasource *ds*})}
             :types {:Ghost {:kind :object
                             :adapter :pg
                             :pg/table :nonexistent_secret_table_xyz
                             :fields {:id {:type :ID}}}
                     :Query {:kind :object
                             :fields {:ghosts {:type [:list :Ghost] :adapter :pg}}}}})
        seen (atom [])
        res (grafir/execute s "{ ghosts { id } }" {:on-error #(swap! seen conj %)})]
    (is (= "Internal server error" (get-in res [:errors 0 :message])))
    (is (not (str/includes? (pr-str res) "nonexistent_secret_table_xyz")))
    (is (= 1 (count @seen)))
    (let [t (:throwable (first @seen))]
      (is (= "42P01" (:sql-state (ex-data t))))
      (is (instance? java.sql.SQLException (ex-cause t))))))


(deftest ^:integration string-uuid-parent-keys-live-test
  (let [s (grafir/compile-schema
            {:adapters {:pg (pg/adapter {:pg/datasource *ds*})}
             :auth-mode :permissive
             :types
             {:Article {:kind :object
                        :adapter :pg
                        :pg/table :f_articles
                        :pg/pk-type :uuid
                        :pg/columns {:author_id :uuid}
                        :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                                 :title {:type [:non-null :String] :pg/type :text}}}
              :Writer {:kind :object
                       :fields {:id {:type [:non-null :ID]}
                                :articles {:type [:non-null [:list [:non-null :Article]]]
                                           :max 10
                                           :adapter :pg
                                           :pg/fk :author_id
                                           :pg/parent-key :id
                                           :pg/parent-key-type :uuid
                                           :args {:sort {:type :String}}
                                           :pg/sorts {:title {:column :title}}}}}
              :Query {:fields {:writers {:type [:non-null [:list [:non-null :Writer]]]
                                         :resolve (fn [_ _ _]
                                                    [{:id (str a-alice)}
                                                     {:id a-bob}
                                                     {:id (str/upper-case (str a-bob))}
                                                     {:id "not-a-uuid"}
                                                     {:id (str a-carol)}])}}}}})
        res (grafir/execute s "{ writers { id articles(sort: \"title\") { title } } }")]
    (testing "string UUID parent keys from a Clojure resolver match grafir-pg child rows"
      (is (nil? (:errors res)))
      (is (= [["A1" "A2" "A3" "A7"]
              ["A4" "A5" "A6"]
              ["A4" "A5" "A6"]
              []
              []]
             (mapv #(mapv :title (:articles %)) (get-in res [:data :writers])))))
    (testing "the response keeps each parent's exact key value"
      (is (= [(str a-alice) (str a-bob) (str/upper-case (str a-bob)) "not-a-uuid" (str a-carol)]
             (mapv :id (get-in res [:data :writers])))))))


(deftest ^:integration scoped-and-consistent-read-timeout-live-test
  (testing "FB-54: run-with-scoped-timeout preserves a shorter parent transaction statement_timeout"
    (jdbc/with-transaction [tx *ds*]
                           (jdbc/execute-one! tx ["SELECT set_config('statement_timeout', '40ms', true)"])
                           (let [rows (pg-exec/execute-sql tx ["SELECT current_setting('statement_timeout') AS st"]
                                                           {:timeout-ms 5000})]
                             (is (= "40ms" (:st (first rows)))))
                           (is (= "40ms" (:st (jdbc/execute-one! tx ["SELECT current_setting('statement_timeout') AS st"]
                                                                 {:builder-fn rs/as-unqualified-maps}))))
                           (try
                             (pg-exec/execute-sql tx ["SELECT pg_sleep(0.2)"] {:timeout-ms 5000})
                             (is false "Expected statement_timeout cancellation")
                             (catch clojure.lang.ExceptionInfo e
                               (is (= "57014" (:sql-state (ex-data e))))))
                           (.rollback tx)))

  (testing "FB-54: consistent-read transaction updates statement_timeout to remaining budget before each step"
    (jdbc/execute! *ds* ["CREATE OR REPLACE VIEW v_slow_articles AS SELECT id, author_id, title, (CASE WHEN pg_sleep(0.12) IS NOT NULL THEN 1 END) AS dummy FROM f_articles"])
    (try
      (let [seen (atom [])
            s (grafir/compile-schema
                {:adapters {:pg (pg/adapter {:pg/datasource *ds* :pg/consistent-read? true})}
                 :auth-mode :permissive
                 :types {:SlowArticle {:kind :object
                                       :adapter :pg
                                       :pg/table :v_slow_articles
                                       :pg/pk-type :uuid
                                       :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                                                :title {:type [:non-null :String] :pg/type :text}}}
                         :Author {:kind :object
                                  :adapter :pg
                                  :pg/table :f_authors
                                  :pg/pk-type :uuid
                                  :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                                           :name {:type [:non-null :String] :pg/type :text}
                                           :articles {:type [:list :SlowArticle]
                                                      :max 10
                                                      :pg/fk :author_id
                                                      :pg/parent-key :id}}}
                         :Query {:fields {:authors {:type [:list :Author]
                                                    :adapter :pg}}}}})
            res (grafir/execute s "{ authors { name articles { title } } }"
                                {:timeout-ms 220
                                 :on-error #(swap! seen conj %)
                                 :on-event (fn [{:keys [event step-id]}]
                                             (when (and (= :step event) (= 0 step-id))
                                               (Thread/sleep 170)))})]
        (is (seq (:errors res)))
        (is (= 1 (count @seen)))
        (is (= "57014" (:sql-state (ex-data (:throwable (first @seen)))))))
      (finally
        (jdbc/execute! *ds* ["DROP VIEW IF EXISTS v_slow_articles"])))))
