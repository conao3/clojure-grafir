(ns grafir.pg.exec-test
  "DB-less unit tests for grafir.pg.exec pure helpers and execution boundaries."
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.sql.cursor :as pg-sql-cursor]
    [grafir.pg.types :as types])
  (:import
    (java.sql
      Array
      Connection
      SQLException)
    (java.util
      UUID)))


(set! *warn-on-reflection* true)


(deftest build-connection-unit-test
  (testing "empty rows produce empty edges and false hasNextPage"
    (is (= {:edges []
            :pageInfo {:hasNextPage false
                       :hasPreviousPage false
                       :startCursor nil
                       :endCursor nil}}
           (pg-exec/build-connection [] {:page-size 3 :has-previous? false}))))

  (testing "slices n+1 rows, strips helper cursor keys, and builds separate or shared cursors"
    (let [rows [{:id "1" :title "A" :_grafir_cursor_v 10 :_grafir_cursor_pk "1"}
                {:id "2" :title "B" :_grafir_cursor_v 20 :_grafir_cursor_pk "2"}
                {:id "3" :title "C" :_grafir_cursor_v 30 :_grafir_cursor_pk "3"}]
          conn (pg-exec/build-connection rows {:page-size 2 :has-previous? true})]
      (is (= [{:id "1" :title "A"} {:id "2" :title "B"}]
             (mapv :node (:edges conn))))
      (is (= {:v 10 :pk "1"} (pg-sql-cursor/decode-cursor (get-in conn [:pageInfo :startCursor]))))
      (is (= {:v 20 :pk "2"} (pg-sql-cursor/decode-cursor (get-in conn [:pageInfo :endCursor]))))
      (is (true? (get-in conn [:pageInfo :hasNextPage])))
      (is (true? (get-in conn [:pageInfo :hasPreviousPage]))))

    (let [shared-rows [{:id "1" :_grafir_cursor_v "1"}]
          shared (pg-exec/build-connection shared-rows {:page-size 2 :shared-cursor-column? true})]
      (is (= {:v "1" :pk "1"} (pg-sql-cursor/decode-cursor (get-in shared [:pageInfo :startCursor]))))
      (is (false? (get-in shared [:pageInfo :hasNextPage]))))))


(deftest dedupe-and-canonical-parent-key-unit-test
  (let [dedupe-keys @#'pg-exec/dedupe-parent-keys
        canonical-key @#'pg-exec/canonical-parent-key
        u1 (UUID/fromString "11111111-1111-1111-1111-111111111111")]
    (testing "dedupe-parent-keys skips nil/missing keys and preserves first-seen order"
      (is (= ["a" "b" "c"]
             (dedupe-keys [{:id "a"} {:id nil} {} {:id "b"} {:id "a"} {:id "c"}] :id))))

    (testing "canonical-parent-key normalizes typed keys and marks invalid values"
      (is (= u1 (canonical-key :uuid u1)))
      (is (= u1 (canonical-key :uuid "11111111-1111-1111-1111-111111111111")))
      (is (= u1 (canonical-key :uuid "11111111-1111-1111-1111-111111111111")))
      (is (= ::pg-exec/invalid (canonical-key :uuid "not-a-uuid")))
      (is (= 42 (canonical-key :int4 "42")))
      (is (= ::pg-exec/invalid (canonical-key :int4 "nan"))))))


(deftest mask-db-error-and-timeout-parsing-unit-test
  (testing "mask-db-error! conceals SQL text and attaches SQLState + cause"
    (let [sql-ex (SQLException. "ERROR: relation secret_users does not exist" "42P01")]
      (try
        (pg-exec/mask-db-error! sql-ex)
        (is false "Expected masked exception")
        (catch clojure.lang.ExceptionInfo e
          (is (= "Database query failed" (ex-message e)))
          (is (= {:grafir/error :db-error
                  :grafir/error-kind :database
                  :grafir/public? false
                  :sql-state "42P01"}
                 (ex-data e)))
          (is (identical? sql-ex (ex-cause e))))))
    (try
      (pg-exec/mask-db-error!)
      (is false "Expected masked exception")
      (catch clojure.lang.ExceptionInfo e
        (is (= :db-error (:grafir/error (ex-data e)))))))

  (testing "parse-pg-timeout-ms parses PostgreSQL GUC unit strings into positive milliseconds"
    (is (nil? (pg-exec/parse-pg-timeout-ms nil)))
    (is (nil? (pg-exec/parse-pg-timeout-ms "0")))
    (is (nil? (pg-exec/parse-pg-timeout-ms "0ms")))
    (is (= 50 (pg-exec/parse-pg-timeout-ms "50")))
    (is (= 50 (pg-exec/parse-pg-timeout-ms "50ms")))
    (is (= 1 (pg-exec/parse-pg-timeout-ms "500us")))
    (is (= 2000 (pg-exec/parse-pg-timeout-ms "2s")))
    (is (= 120000 (pg-exec/parse-pg-timeout-ms "2min")))
    (is (= 3600000 (pg-exec/parse-pg-timeout-ms "1h")))
    (is (= 86400000 (pg-exec/parse-pg-timeout-ms "1d")))))


(deftest bind-jdbc-param-and-exec-boundaries-unit-test
  (testing "bind-jdbc-param converts pg-array wrappers through Connection.createArrayOf"
    (let [created (atom [])
          fake-conn (reify Connection
                      (createArrayOf
                        [_ type-name elements]
                        (let [v (vec elements)]
                          (swap! created conj [type-name v])
                          (reify Array
                            (getBaseTypeName [_] type-name)

                            (getArray [_] elements)))))
          u1 (UUID/fromString "11111111-1111-1111-1111-111111111111")]
      (is (= "plain" (types/bind-jdbc-param fake-conn "plain")))
      (let [arr1 (types/bind-jdbc-param fake-conn (types/pg-array :uuid [(str u1)]))
            arr2 (types/bind-jdbc-param fake-conn (types/pg-array :citext ["A@B.test"]))
            arr3 (types/bind-jdbc-param fake-conn (types/pg-array [:pg-enum :post_status] [:published]))]
        (is (instance? Array arr1))
        (is (instance? Array arr2))
        (is (instance? Array arr3))
        (is (= [["uuid" [u1]]
                ["citext" ["A@B.test"]]
                ["post_status" ["published"]]]
               @created)))))

  (testing "execute-sql and execute-step validate missing datasource, timeout-ms, empty batch keys, and step kinds"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing PostgreSQL datasource"
          (pg-exec/execute-sql nil ["SELECT 1"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid :timeout-ms"
          (pg-exec/execute-sql :fake-ds ["SELECT 1"] {:timeout-ms 0})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid :timeout-ms"
          (pg-exec/execute-sql :fake-ds ["SELECT 1"] {:timeout-ms -10})))
    (is (= {}
           (pg-exec/execute-step {}
                                 {:step/kind :pg/batch-select
                                  :pg/parent-key-field :id
                                  :pg/parent-key-type :uuid
                                  :pg/sql ["SELECT 1" :$parent-keys]}
                                 [{:id nil}])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported grafir-pg step kind"
          (pg-exec/execute-step {:datasource :fake} {:step/kind :pg/unknown} [])))))
