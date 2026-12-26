(ns grafir.sqlite.core-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [grafir.core :as grafir]
    [grafir.sqlite.core :as sqlite])
  (:import
    (java.io
      File)
    (java.sql
      Connection)))


(set! *warn-on-reflection* true)


(def item
  {:kind :object
   :sqlite/table "items"
   :fields {:id {:type :Int}
            :label {:type :String}
            :active {:type :Boolean}}})


(def id-arg {:id {:type [:non-null :Int]}})


(def definition
  {:auth-mode :permissive
   :adapters {:sqlite sqlite/adapter}
   :types {:Item item
           :Query {:fields {:item {:type :Item :adapter :sqlite :args id-arg}
                            :items {:type [:list :Item] :adapter :sqlite :max 2
                                    :args {:label {:type :String}
                                           :active {:type :Boolean}
                                           :limit {:type :Int}
                                           :offset {:type :Int}}}}}
           :Mutation {:fields {:create {:type :Item :args (:fields item)
                                        :resolve (sqlite/mutation :insert item)}
                               :edit {:type :Item :args (assoc id-arg :label {:type :String})
                                      :resolve (sqlite/mutation :update item)}
                               :remove {:type :Item :args id-arg
                                        :resolve (sqlite/mutation :delete item)}}}}})


(def compiled (grafir/compile-schema definition))


(defn- run-query
  [db query]
  (grafir/execute compiled query {:ctx {:sqlite/connection db}}))


(defn- init!
  [^Connection db]
  (with-open [stmt (.createStatement db)]
    (.execute stmt "CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT, active INTEGER)")))


(deftest crud-test
  (with-open [db (sqlite/open)]
    (init! db)
    (is (= {:data {:create {:id 1 :active false} :edit {:label "new"}}}
           (run-query db "mutation { create(id:1 label:\"old\" active:false){id active}
                                      edit(id:1 label:\"new\"){label} }")))
    (is (= {:data {:item {:label "new"}}} (run-query db "{item(id:1){label}}")))
    (is (= {:data {:remove {:id 1}}} (run-query db "mutation {remove(id:1){id}}")))
    (is (= {:data {:item nil}} (run-query db "{item(id:1){id}}")))
    (is (= {:data {:edit nil}} (run-query db "mutation {edit(id:1 label:\"x\"){id}}")))))


(deftest filter-and-pagination-test
  (with-open [db (sqlite/open)]
    (init! db)
    (is (nil? (:errors (run-query db "mutation { a:create(id:3 active:true){id}
                                                b:create(id:1 active:true){id}
                                                c:create(id:2 active:false label:\"two\"){id} }"))))
    (is (= {:data {:items [{:id 1} {:id 2}]}} (run-query db "{items{id}}")))
    (is (= {:data {:items [{:id 3}]}}
           (run-query db "{items(active:true label:null limit:1 offset:1){id}}")))
    (is (= {:data {:items []}} (run-query db "{items(limit:0){id}}")))
    (is (seq (:errors (run-query db "{items(offset:-1){id}}"))))))


(deftest parameterization-test
  (let [payload "x' OR 1=1; DROP TABLE items; --"
        query (str "{items(label:\"" payload "\"){id}}")
        [sql & params] (-> (grafir/explain compiled query) :plan/steps first :sqlite/sql)]
    (is (= [payload 2 0] params))
    (is (not (str/includes? sql payload)))
    (with-open [db (sqlite/open)]
      (init! db)
      (is (nil? (:errors (run-query db (str "mutation {create(id:5 label:\"" payload "\"){id}}")))))
      (is (= {:data {:items [{:id 5}]}} (run-query db query))))))


(deftest error-test
  (doseq [invalid [(assoc-in definition [:types :Item :sqlite/table] "items; SELECT 1")
                   (assoc-in definition [:types :Query :fields :items :args :unknown] {:type :Int})]]
    (is (thrown? Exception (grafir/compile-schema invalid))))
  (let [masked (grafir/compile-schema
                 (assoc-in definition [:types :Item :fields :label]
                           {:type :String :auth [:role :admin] :on-deny :mask}))]
    (is (thrown? Exception (grafir/explain masked "{items(label:\"secret\"){id}}"))))
  (with-open [db (sqlite/open)]
    (init! db)
    (let [insert "mutation {create(id:1){id}}"]
      (is (nil? (:errors (run-query db insert))))
      (let [response (run-query db insert)]
        (is (seq (:errors response)))
        (is (not (str/includes? (pr-str response) "UNIQUE")))))))


(deftest file-test
  (let [file (File/createTempFile "grafir" ".db")]
    (try
      (with-open [db (sqlite/open (.getPath file))]
        (init! db)
        (is (nil? (:errors (run-query db "mutation {create(id:4){id}}")))))
      (with-open [db (sqlite/open (.getPath file))]
        (is (= {:data {:item {:id 4}}} (run-query db "{item(id:4){id}}"))))
      (finally (.delete file)))))


(deftest mutation-guards-test
  (with-open [db (sqlite/open)]
    (init! db)
    (let [ctx {:sqlite/connection db}]
      ((sqlite/mutation :insert item) ctx {:id 1 :label "kept"} nil)
      (doseq [[op args] [[:update {:label "missing id"}]
                         [:update {:id 1}]
                         [:update {:id 1 :unknown "unexpected"}]
                         [:delete {:id nil}]
                         [:delete {:id 1 :label "extra"}]]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid SQLite mutation arguments"
              ((sqlite/mutation op item) ctx args nil))))
      (is (= {:data {:items [{:label "kept"}]}} (run-query db "{items{label}}"))))))
