(ns grafir.http-test
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.http :as http]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(def ^:private test-schema
  (schema/compile-schema
    {:auth-mode :permissive
     :default-list-max 20
     :types {:Item {:kind :object
                    :fields {:id {:type [:non-null :ID]}
                             :name {:type [:non-null :String]}}}
             :Query {:fields {:hello {:type :String
                                      :args {:who {:type :String :default "world"}}
                                      :resolve (fn [_ {:keys [who]} _] (str "Hello, " who))}
                              :items {:type [:list :Item]
                                      :max 20
                                      :resolve (fn [_ _ _] [{:id "1" :name "A"}])}}}
             :Mutation {:fields {:ping {:type :String
                                        :resolve (fn [_ _ _] "pong")}}}}}))


(defn- parse-body
  [resp]
  (json/read-str (:body resp) :key-fn keyword))


(deftest post-and-get-requests-test
  (let [handler (http/ring-handler {:schema test-schema})]
    (testing "POST application/json with query and variables"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/json"
                                     "accept" "application/graphql-response+json"}
                           :body (json/write-str {:query "query Hi($w: String) { hello(who: $w) }"
                                                  :variables {:w "Grafir"}
                                                  :operationName "Hi"})})]
        (is (= 200 (:status resp)))
        (is (str/starts-with? (get-in resp [:headers "content-type"]) "application/graphql-response+json"))
        (is (= {:data {:hello "Hello, Grafir"}} (parse-body resp)))))

    (testing "POST application/graphql"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/graphql"}
                           :body "{ hello }"})]
        (is (= 200 (:status resp)))
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))))

    (testing "GET query succeeds"
      (let [resp (handler {:request-method :get
                           :headers {"accept" "application/json"}
                           :query-string "query=%7B+hello+%7D"})]
        (is (= 200 (:status resp)))
        (is (str/starts-with? (get-in resp [:headers "content-type"]) "application/json"))
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))))

    (testing "GET rejects Mutation with HTTP 405"
      (let [resp (handler {:request-method :get
                           :headers {"accept" "application/graphql-response+json"}
                           :query-params {"query" "mutation { ping }"}})]
        (is (= 405 (:status resp)))
        (is (seq (:errors (parse-body resp))))))))


(deftest content-negotiation-and-cost-limit-test
  (let [handler (http/ring-handler {:schema test-schema
                                    :max-cost 5})]
    (testing "application/graphql-response+json returns HTTP 400 on validation/cost error"
      (let [resp-val (handler {:request-method :post
                               :headers {"accept" "application/graphql-response+json"}
                               :body (json/write-str {:query "{ nonexistent }"})})
            resp-cost (handler {:request-method :post
                                :headers {"accept" "application/graphql-response+json"}
                                :body (json/write-str {:query "{ items { id name } }"})})]
        (is (= 400 (:status resp-val)))
        (is (= 400 (:status resp-cost)))
        (is (= "COST_LIMIT_EXCEEDED" (get-in (parse-body resp-cost) [:errors 0 :extensions :code])))))

    (testing "application/json returns HTTP 200 on GraphQL validation/cost error"
      (let [resp (handler {:request-method :post
                           :headers {"accept" "application/json"}
                           :body (json/write-str {:query "{ nonexistent }"})})]
        (is (= 200 (:status resp)))
        (is (seq (:errors (parse-body resp))))))))


(deftest trusted-only-and-wrap-plan-middleware-test
  (let [q "{ hello }"
        store (plan/trusted-store test-schema {:hi q})
        seen-in-mw (atom nil)
        seen-in-hook (atom nil)
        base-handler (http/ring-handler {:schema test-schema
                                         :trusted-store store
                                         :trusted-only? true})
        wrapped ((http/wrap-plan test-schema {:trusted-store store
                                              :trusted-only? true
                                              :on-plan (fn [_ p] (reset! seen-in-hook p))})
                 (fn [req]
                   (reset! seen-in-mw {:plan (:grafir/plan req)
                                       :cost (:grafir/cost-bound req)})
                   (base-handler req)))]

    (testing "rejects ad-hoc query when trusted-only? is true"
      (let [resp (wrapped {:request-method :post
                           :headers {"accept" "application/graphql-response+json"}
                           :body (json/write-str {:query q})})]
        (is (= 400 (:status resp)))
        (is (= "UNTRUSTED_DOCUMENT" (get-in (parse-body resp) [:errors 0 :extensions :code])))))

    (testing "accepts registered documentId and exposes plan + cost-bound to Ring middleware"
      (let [resp (wrapped {:request-method :post
                           :headers {"accept" "application/graphql-response+json"}
                           :body (json/write-str {:documentId "hi"})})]
        (is (= 200 (:status resp)))
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))
        (is (some? (:plan @seen-in-mw)))
        (is (= (:plan @seen-in-mw) @seen-in-hook))
        (is (pos-int? (:cost @seen-in-mw)))))))
