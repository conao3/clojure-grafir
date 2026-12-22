(ns grafir.http-options-test
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.exec :as exec]
    [grafir.http :as http]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema])
  (:import
    (java.io
      ByteArrayInputStream)
    (java.nio.charset
      StandardCharsets)))


(set! *warn-on-reflection* true)


(def ^:private calls (atom []))


(def ^:private test-schema
  (schema/compile-schema
    {:auth-mode :permissive
     :introspection? false
     :introspection-disabled-message "Introspection is off"
     :types {:Item {:kind :object
                    :fields {:id {:type [:non-null :ID]}}}
             :Query {:fields {:hello {:type :String
                                      :args {:who {:type :String}}
                                      :resolve (fn [_ {:keys [who]} _]
                                                 (swap! calls conj :hello)
                                                 (str "Hello, " (or who "world") "/"))}
                              :secret {:type :String
                                       :resolve (fn [_ _ _]
                                                  (throw (ex-info "Login required"
                                                                  {:grafir/public? true
                                                                   :extensions {:code "UNAUTHENTICATED"
                                                                                :http {:status 401
                                                                                       :headers {"www-authenticate" "Bearer"}}}})))}
                              :items {:type [:list :Item]
                                      :max 10
                                      :resolve (fn [_ _ _] [{:id "1"}])}}}
             :Mutation {:fields {:bump {:type :String
                                        :args {:n {:type [:non-null :Int]}}
                                        :resolve (fn [_ _ _]
                                                   (swap! calls conj :bump)
                                                   "bumped")}}}}}))


(defn- body
  [resp]
  (json/read-str (:body resp) :key-fn keyword))


(defn- request
  [method & {:keys [headers body query-string]}]
  (cond-> {:request-method method :headers (or headers {})}
    body (assoc :body (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8)))
    query-string (assoc :query-string query-string)))


(defn- post-json
  [payload & {:as extra-headers}]
  (request :post
           :headers (merge {"content-type" "application/json"} extra-headers)
           :body (if (string? payload) payload (json/write-str payload))))


(defn- message
  [resp]
  (get-in (body resp) [:errors 0 :message]))


(defn- code
  [resp]
  (get-in (body resp) [:errors 0 :extensions :code]))


(deftest csrf-prevention-test
  (let [handler (http/ring-handler {:schema test-schema :csrf-prevention true})
        custom (http/ring-handler {:schema test-schema :csrf-prevention {:request-headers ["x-csrf"]}})
        get-hello (fn [headers] (request :get :headers headers :query-string "query=%7B%20hello%20%7D"))]
    (testing "a GET without Content-Type or preflight header is blocked"
      (let [resp (handler (get-hello {}))]
        (is (= 400 (:status resp)))
        (is (= "BAD_REQUEST" (code resp)))
        (is (str/starts-with? (message resp) "This operation has been blocked as a potential Cross-Site Request Forgery"))
        (is (str/ends-with? (message resp) "x-apollo-operation-name, apollo-require-preflight\n"))))
    (testing "a non-empty preflight header or a non-simple Content-Type admits the request"
      (is (= 200 (:status (handler (get-hello {"apollo-require-preflight" "true"})))))
      (is (= 200 (:status (handler (get-hello {"X-Apollo-Operation-Name" "Q"})))))
      (is (= 400 (:status (handler (get-hello {"apollo-require-preflight" ""})))))
      (is (= 200 (:status (handler (post-json {:query "{ hello }"}))))))
    (testing "simple Content-Types are blocked, parameters and case ignored"
      (doseq [ct ["text/plain" "Text/Plain; charset=utf-8" "multipart/form-data; boundary=x"
                  "application/x-www-form-urlencoded"]]
        (is (= "BAD_REQUEST" (code (handler (request :post :headers {"content-type" ct} :body "{}")))) ct)))
    (testing "custom request headers replace the defaults"
      (is (= 200 (:status (custom (get-hello {"x-csrf" "1"})))))
      (is (= 400 (:status (custom (get-hello {"apollo-require-preflight" "true"})))))
      (is (str/ends-with? (message (custom (get-hello {}))) "following headers: x-csrf\n")))
    (testing "without the option nothing is blocked"
      (is (= 200 (:status ((http/ring-handler {:schema test-schema}) (get-hello {}))))))))


(deftest apollo-request-dialect-test
  (let [handler (http/ring-handler {:schema test-schema :request-dialect :apollo :result-headers {"cache-control" "no-store"}})
        bad (fn [resp expected]
              (is (= 400 (:status resp)) expected)
              (is (= expected (message resp)))
              (is (= "BAD_REQUEST" (code resp)))
              (is (nil? (get-in resp [:headers "cache-control"])) expected))]
    (testing "POST body validation"
      (bad (handler (post-json "")) "POST body missing, invalid Content-Type, or JSON object has no keys.")
      (bad (handler (post-json {})) "POST body missing, invalid Content-Type, or JSON object has no keys.")
      (bad (handler (post-json "\"query\"")) "POST body missing, invalid Content-Type, or JSON object has no keys.")
      (bad (handler (request :post :headers {"content-type" "application/graphql"} :body "{ hello }"))
           "POST body missing, invalid Content-Type, or JSON object has no keys.")
      (bad (handler (post-json {:query 42})) "GraphQL queries must be strings.")
      (bad (handler (post-json {:query "{ hello }" :variables "{}"}))
           "`variables` in a POST body should be provided as an object, not a recursively JSON-encoded string.")
      (bad (handler (post-json {:query "{ hello }" :extensions "{}"}))
           "`extensions` in a POST body should be provided as an object, not a recursively JSON-encoded string.")
      (bad (handler (post-json {:query "{ hello }" :variables []})) "`variables` in a POST body must be an object if provided.")
      (bad (handler (post-json {:query "{ hello }" :extensions []})) "`extensions` in a POST body must be an object if provided.")
      (bad (handler (post-json {:query "{ hello }" :operationName 1})) "`operationName` in a POST body must be a string if provided.")
      (bad (handler (post-json [{:query "{ hello }"}])) "Operation batching disabled."))
    (testing "malformed JSON"
      (let [resp (handler (post-json "{"))]
        (is (= 400 (:status resp)))
        (is (= "BAD_REQUEST" (code resp)))))
    (testing "JSON structured syntax suffix Content-Types are JSON"
      (is (= {:data {:hello "Hello, world/"}}
             (body (handler (request :post :headers {"content-type" "application/vnd.api+json"}
                                     :body "{\"query\":\"{ hello }\"}"))))))
    (testing "a missing query is a GraphQL request error"
      (doseq [payload [{:query ""} {:query nil :variables {}}]]
        (let [resp (handler (post-json payload))]
          (is (= 400 (:status resp)))
          (is (= "GraphQL operations must contain a non-empty `query` or a `persistedQuery` extension." (message resp)))
          (is (= "no-store" (get-in resp [:headers "cache-control"]))))))
    (testing "GET validation"
      (let [resp (handler (request :get :headers {"content-type" "application/xml"} :query-string "query=%7B%20hello%20%7D"))]
        (is (= 415 (:status resp)))
        (is (= "GET requests may not have a content-type header other than application/json." (message resp))))
      (is (= 200 (:status (handler (request :get :headers {"content-type" "application/json"}
                                            :query-string "query=%7B%20hello%20%7D")))))
      (bad (handler (request :get :query-string "query=%7B%20hello%20%7D&query=x"))
           "The 'query' search parameter may only be specified once.")
      (bad (handler (request :get :query-string "query=%7B%20hello%20%7D&variables=%7B"))
           "The variables search parameter contains invalid JSON.")
      (bad (handler (request :get :query-string "query=%7B%20hello%20%7D&variables=%5B%5D"))
           "The variables search parameter should contain a JSON-encoded object.")
      (is (= {:data {:hello "Hello, a b%zz/"}}
             (body (handler (request :get :query-string "query=query(%24w%3A%20String)%7Bhello(who%3A%24w)%7D&variables=%7B%22w%22%3A%22a+b%25zz%22%7D"))))))
    (testing "a Mutation over GET answers 405 before variable coercion and runs nothing"
      (reset! calls [])
      (let [resp (handler (request :get :query-string "query=mutation(%24n%3A%20Int!)%7Bbump(n%3A%24n)%7D"))]
        (is (= 405 (:status resp)))
        (is (= "POST" (get-in resp [:headers "allow"])))
        (is (= "no-store" (get-in resp [:headers "cache-control"])))
        (is (= "GET requests only support query operations, not mutation operations" (message resp)))
        (is (= "BAD_REQUEST" (code resp)))
        (is (= [] @calls))))))


(deftest grafir-dialect-get-mutation-test
  (let [resp ((http/ring-handler {:schema test-schema})
              (request :get :query-string "query=mutation(%24n%3A%20Int!)%7Bbump(n%3A%24n)%7D"))]
    (is (= 405 (:status resp)))
    (is (= "POST" (get-in resp [:headers "allow"])))
    (is (= "METHOD_NOT_ALLOWED" (code resp)))))


(deftest automatic-persisted-queries-test
  (let [cache (http/apq-cache-atom)
        handler (http/ring-handler {:schema test-schema :apq {:cache cache :max-entries 2}})
        apq (fn [h q & {:keys [version] :or {version 1}}]
              (post-json (cond-> {:extensions {:persistedQuery {:version version :sha256Hash h}}}
                           q (assoc :query q))))
        q1 "{ hello }"
        h1 (plan/sha256-hex q1)]
    (testing "an unknown hash answers PERSISTED_QUERY_NOT_FOUND with HTTP 200"
      (let [resp (handler (apq h1 nil))]
        (is (= 200 (:status resp)))
        (is (= "PERSISTED_QUERY_NOT_FOUND" (code resp)))
        (is (= "private, no-cache, must-revalidate" (get-in resp [:headers "cache-control"])))))
    (testing "a query with its hash registers it, then the hash alone runs it"
      (is (= {:data {:hello "Hello, world/"}} (body (handler (apq h1 q1)))))
      (is (= {:data {:hello "Hello, world/"}} (body (handler (apq h1 nil))))))
    (testing "a mismatched hash or another version answers HTTP 400"
      (let [resp (handler (apq "abc" q1))]
        (is (= 400 (:status resp)))
        (is (= "provided sha does not match query" (message resp))))
      (let [resp (handler (apq h1 nil :version 2))]
        (is (= 400 (:status resp)))
        (is (= "Unsupported persisted query version" (message resp)))))
    (testing "an invalid query is not registered"
      (let [bad "{ nope }"
            h (plan/sha256-hex bad)]
        (is (= "GRAPHQL_VALIDATION_FAILED" (code (handler (apq h bad)))))
        (is (= "PERSISTED_QUERY_NOT_FOUND" (code (handler (apq h nil)))))))
    (testing "the oldest entries beyond :max-entries are evicted"
      (let [q2 "{ items { id } }"
            q3 "{ a: hello }"]
        (handler (apq (plan/sha256-hex q2) q2))
        (handler (apq (plan/sha256-hex q3) q3))
        (is (= 2 (count (:entries @cache))))
        (is (= "PERSISTED_QUERY_NOT_FOUND" (code (handler (apq h1 nil)))))
        (is (= {:data {:a "Hello, world/"}} (body (handler (apq (plan/sha256-hex q3) nil)))))))
    (testing ":trusted-only? neither registers nor runs ad-hoc documents"
      (let [store (plan/trusted-store test-schema {"items" "{ items { id } }"})
            strict (http/ring-handler {:schema test-schema :apq {:cache (http/apq-cache-atom)}
                                       :trusted-store store :trusted-only? true})
            q "{ hello }"]
        (is (= "UNTRUSTED_DOCUMENT" (code (strict (apq (plan/sha256-hex q) q)))))
        (is (= {:data {:items [{:id "1"}]}}
               (body (strict (apq (plan/sha256-hex "{ items { id } }") nil)))))))))


(deftest negotiation-options-test
  (let [handler (http/ring-handler {:schema test-schema
                                    :media-types [:json :graphql-response+json]
                                    :reject-unacceptable? true})
        post (fn [accept] (post-json {:query "{ hello }"} "accept" accept))
        ct (fn [resp] (get-in resp [:headers "content-type"]))]
    (is (= "application/json; charset=utf-8" (ct (handler (post-json {:query "{ hello }"})))))
    (is (= "application/json; charset=utf-8" (ct (handler (post "*/*")))))
    (is (= "application/graphql-response+json; charset=utf-8"
           (ct (handler (post "application/graphql-response+json, application/json;q=0.9")))))
    (testing "an Accept header accepting neither type answers 406 after request validation"
      (let [resp (handler (post "text/plain"))]
        (is (= 406 (:status resp)))
        (is (= "application/json; charset=utf-8" (ct resp)))
        (is (= (str "An 'accept' header was provided for this request which does not accept "
                    "application/json; charset=utf-8 or application/graphql-response+json; charset=utf-8")
               (message resp))))
      (is (= 400 (:status (handler (post-json "" "accept" "text/plain"))))))
    (is (nil? (http/negotiate-media-type {:headers {"accept" "text/html"}} [:json])))
    (is (= :json (http/negotiate-media-type {:headers {}} [:json :graphql-response+json])))))


(deftest status-and-error-options-test
  (let [handler (http/ring-handler {:schema test-schema
                                    :request-error-status 400
                                    :error-http-extensions? true
                                    :error-locations? true
                                    :default-error-code "INTERNAL_SERVER_ERROR"
                                    :format-error #(assoc % :seen true)
                                    :result-headers {"cache-control" "no-store"}
                                    :media-types [:json]
                                    :limits {:max-depth 64}})]
    (testing "request errors answer :request-error-status with application/json"
      (is (= 400 (:status (handler (post-json {:query "{ nope }"})))))
      (is (= 200 (:status ((http/ring-handler {:schema test-schema :media-types [:json]})
                           (post-json {:query "{ nope }"}))))))
    (testing "extensions.http sets the status and headers with data present and is stripped"
      (let [resp (handler (post-json {:query "query {\n  hello\n  secret\n}"}))
            err (get-in (body resp) [:errors 0])]
        (is (= 401 (:status resp)))
        (is (= "Bearer" (get-in resp [:headers "www-authenticate"])))
        (is (= "no-store" (get-in resp [:headers "cache-control"])))
        (is (= {:message "Login required"
                :locations [{:line 3 :column 3}]
                :path ["secret"]
                :extensions {:code "UNAUTHENTICATED"}
                :seen true}
               err))
        (is (str/starts-with? (:body resp) "{\"errors\":[{\"message\":\"Login required\",\"locations\":[{\"line\":3,\"column\":3}],\"path\":[\"secret\"],\"extensions\":{\"code\":\"UNAUTHENTICATED\"},\"seen\":true}],\"data\":"))))
    (testing "locations resolve through aliases and fragments"
      (let [resp (handler (post-json {:query "query { ...F }\nfragment F on Query { s: secret }"}))]
        (is (= [{:line 2 :column 23}] (get-in (body resp) [:errors 0 :locations])))
        (is (= ["s"] (get-in (body resp) [:errors 0 :path])))))
    (testing "errors without a code get :default-error-code"
      (let [nn-schema (schema/compile-schema
                        {:auth-mode :permissive
                         :types {:Query {:fields {:must {:type [:non-null :String]
                                                         :resolve (fn [_ _ _] nil)}}}}})
            resp ((http/ring-handler {:schema nn-schema :default-error-code "INTERNAL_SERVER_ERROR"})
                  (post-json {:query "{ must }"}))]
        (is (= "INTERNAL_SERVER_ERROR" (code resp)))))
    (testing "rejected HTTP requests carry no :result-headers"
      (let [resp (handler (request :post :headers {"content-type" "text/plain"} :body "x"))]
        (is (= 415 (:status resp)))
        (is (nil? (get-in resp [:headers "cache-control"])))))))


(deftest encoding-and-error-response-options-test
  (let [handler (http/ring-handler {:schema test-schema
                                    :request-dialect :apollo
                                    :write-json #(json/write-str % :escape-slash false)
                                    :read-json json/read-str
                                    :trailing-newline? true
                                    :max-body-bytes 64
                                    :error-response-fn (fn [_ kind response]
                                                         (case kind
                                                           :payload-too-large {:status 413 :headers {} :body "too large"}
                                                           :malformed-json {:status 400 :headers {} :body "bad json"}
                                                           response))})]
    (is (= "{\"data\":{\"hello\":\"Hello, world/\"}}\n" (:body (handler (post-json {:query "{ hello }"})))))
    (is (= "too large" (:body (handler (post-json {:query (str "{ hello } #" (apply str (repeat 100 "x")))})))))
    (testing "a declared Content-Length above the limit is rejected before reading"
      (is (= 413 (:status (handler (assoc-in (post-json {:query "{ hello }"}) [:headers "content-length"] "1000")))))
      (is (= 413 (:status ((http/ring-handler {:schema test-schema :max-body-bytes 64})
                           (assoc-in (post-json {:query "{ hello }"}) [:headers "content-length"] "1000"))))))
    (is (= "bad json" (:body (handler (post-json "{")))))
    (is (= 400 (:status (handler (post-json "")))))))


(deftest introspection-disabled-message-test
  (let [res (exec/execute test-schema "query { items { id } __schema { queryType { name } } }")]
    (is (not (contains? res :data)))
    (is (= [{:message "Introspection is off"
             :locations [{:line 1 :column 22}]
             :extensions {:validationErrorCode "INTROSPECTION_DISABLED"
                          :code "GRAPHQL_VALIDATION_FAILED"}}]
           (:errors res)))
    (is (= [:validationErrorCode :code] (keys (get-in res [:errors 0 :extensions]))))))
