(ns grafir.http-request-bodies-test
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.http :as http]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(def ^:private test-schema
  (schema/compile-schema
    {:types {:Query {:fields {:hello {:type :String
                                      :args {:name {:type :String}}
                                      :resolve (fn [_ args _] (str "Hello, " (:name args "anon")))}}}}}))


(defn- body
  [resp]
  (json/read-str (:body resp) :key-fn keyword))


(defn- post
  [payload]
  {:request-method :post
   :headers {"content-type" "application/json" "accept" "application/json"}
   :body payload})


;; ---------------------------------------------------------------------------
;; Pre-parsed bodies
;; ---------------------------------------------------------------------------

(deftest apollo-dialect-accepts-pre-parsed-bodies-test
  (let [handler (http/ring-handler {:schema test-schema :request-dialect :apollo :allow-batch? true})]
    (testing "a map body decoded by upstream middleware"
      (is (= {:data {:hello "Hello, Ada"}}
             (body (handler (post {"query" "query Q($n: String) { hello(name: $n) }"
                                   "variables" {"n" "Ada"}})))))
      (is (= {:data {:hello "Hello, Ada"}}
             (body (handler (post {:query "{ hello(name: \"Ada\") }"}))))))
    (testing "a vector body is a batch"
      (is (= [{:data {:hello "Hello, anon"}} {:data {:hello "Hello, Bo"}}]
             (body (handler (post [{"query" "{ hello }"}
                                   {"query" "{ hello(name: \"Bo\") }"}]))))))
    (testing "Apollo request validation still applies to a decoded body"
      (let [resp (handler (post {}))]
        (is (= 400 (:status resp)))
        (is (= "BAD_REQUEST" (get-in (body resp) [:errors 0 :extensions :code]))))
      (let [resp (handler (post {"query" "{ hello }" "variables" "{}"}))]
        (is (= 400 (:status resp)))
        (is (str/includes? (get-in (body resp) [:errors 0 :message]) "`variables`"))))
    (testing "a string body is still read and limited by :max-body-bytes"
      (let [small (http/ring-handler {:schema test-schema :request-dialect :apollo :max-body-bytes 16})]
        (is (= 413 (:status (small (post (json/write-str {"query" "{ hello }"}))))))
        (is (= {:data {:hello "Hello, anon"}}
               (body (small (post {"query" "{ hello }"}))))
            "a decoded body is the upstream middleware's size responsibility")))))


;; ---------------------------------------------------------------------------
;; APQ options
;; ---------------------------------------------------------------------------

(defn- apq-request
  [query]
  (post (json/write-str {"query" query
                         "extensions" {"persistedQuery" {"version" 1
                                                         "sha256Hash" (plan/sha256-hex query)}}})))


(deftest apq-option-is-validated-when-the-handler-is-built-test
  (doseq [apq [true
               {}
               {:cache {}}
               {:cache (http/apq-cache-atom) :max-entries 0}
               {:cache (http/apq-cache-atom) :max-entries "10"}
               {:cache (http/apq-cache-atom) :max-entry-bytes -1}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":apq"
          (http/ring-handler {:schema test-schema :apq apq}))
        (pr-str apq))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":apq"
          (http/wrap-plan test-schema {:apq apq}))
        (pr-str apq)))
  (is (fn? (http/ring-handler {:schema test-schema
                               :apq {:cache (http/apq-cache-atom)
                                     :max-entries 10
                                     :max-entry-bytes 1024}}))))


(deftest apq-max-entry-bytes-test
  (let [cache (http/apq-cache-atom)
        handler (http/ring-handler {:schema test-schema
                                    :apq {:cache cache :max-entry-bytes 32}})
        small "{ hello }"
        large "{ hello(name: \"a name that makes this document longer than the limit\") }"]
    (testing "a document within the limit is registered"
      (is (= {:data {:hello "Hello, anon"}} (body (handler (apq-request small)))))
      (is (= #{(plan/sha256-hex small)} (set (keys (:entries @cache))))))
    (testing "a document above the limit runs without being stored"
      (is (str/starts-with? (get-in (body (handler (apq-request large))) [:data :hello]) "Hello, a name"))
      (is (= #{(plan/sha256-hex small)} (set (keys (:entries @cache))))))
    (testing "the default limit is 65536 bytes"
      (is (= 65536 http/default-apq-max-entry-bytes)))))


(deftest json-request-validation-test
  (doseq [dialect [:grafir :apollo]]
    (let [handler (http/ring-handler {:schema test-schema :request-dialect dialect :allow-batch? true})
          status (fn [payload] (:status (handler (post payload))))
          query {:query "{ hello }"}
          text (json/write-str query)]
      (is (= 200 (status (str text " \t\r\n"))))
      (doseq [suffix ["garbage" "{}" "\f"]]
        (is (= 400 (status (str text suffix)))))
      (doseq [ext [nil {}]]
        (is (= 200 (status (assoc query :extensions ext)))))
      (is (= 400 (status (json/write-str (assoc query :extensions 3)))))
      (is (= 400 (status [query (assoc query :extensions false)]))))))
