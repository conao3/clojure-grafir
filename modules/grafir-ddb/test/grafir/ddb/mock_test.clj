(ns grafir.ddb.mock-test
  (:require
    [clojure.data.json :as json]
    [clojure.test :refer [deftest is]]
    [grafir.ddb.mock :as mock])
  (:import
    (clojure.lang
      ExceptionInfo)
    (com.sun.net.httpserver
      HttpExchange
      HttpHandler
      HttpServer)
    (java.net
      InetSocketAddress)))


(set! *warn-on-reflection* true)


(deftest in-process-test
  (let [items (atom {})
        item {"id" {"S" "abc"}}
        invoke (mock/client
                 {:transport
                  (fn [operation request]
                    (case operation
                      "PutItem" (let [row (get request "Item")]
                                  (swap! items assoc (get row "id") row)
                                  {})
                      "GetItem" {"Item" (get @items (get-in request ["Key" "id"]))}
                      (throw (ex-info "Unsupported operation" {}))))})]
    (is (= {} (invoke "PutItem" {"Item" item})))
    (is (= {"Item" item} (invoke "GetItem" {"Key" item})))
    (is (thrown-with-msg? ExceptionInfo #"Unsupported operation" (invoke "Scan" {})))))


(deftest endpoint-test
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        captured (atom nil)
        invoke (mock/client {:endpoint (str "http://127.0.0.1:" (.getPort (.getAddress server)))})]
    (try
      (.createContext server "/"
                      (reify HttpHandler
                        (handle
                          [_ exchange]
                          (with-open [^HttpExchange exchange exchange]
                            (let [headers (.getRequestHeaders exchange)
                                  target (.getFirst headers "X-Amz-Target")
                                  body (.getBytes "{\"TableNames\":[]}" "UTF-8")]
                              (reset! captured [(.getRequestMethod exchange) target
                                                (.getFirst headers "Content-Type")
                                                (json/read-str (slurp (.getRequestBody exchange)))])
                              (.sendResponseHeaders exchange (if (= target "DynamoDB_20120810.ListTables") 200 400)
                                                    (alength body))
                              (.write (.getResponseBody exchange) body))))))
      (.start server)
      (is (= {"TableNames" []} (invoke "ListTables" {"Limit" 10})))
      (is (= ["POST" "DynamoDB_20120810.ListTables" "application/x-amz-json-1.0" {"Limit" 10}]
             @captured))
      (is (= 400 (try (invoke "Invalid" {}) (catch ExceptionInfo e (:status (ex-data e))))))
      (finally (.stop server 0)))))


(deftest configuration-test
  (doseq [opts [{} {:endpoint "https://example.com"}
                {:transport identity :endpoint "http://localhost:5000"}]]
    (is (thrown? ExceptionInfo (mock/client opts)))))
