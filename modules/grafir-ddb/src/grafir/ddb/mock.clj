(ns ^:no-doc grafir.ddb.mock
  "Per-fixture DynamoDB JSON transport for local mocks."
  (:require
    [clojure.data.json :as json])
  (:import
    (java.net
      URI)
    (java.net.http
      HttpClient
      HttpRequest
      HttpRequest$BodyPublishers
      HttpResponse$BodyHandlers)
    (java.nio.charset
      StandardCharsets)
    (java.time
      Duration)))


(set! *warn-on-reflection* true)


(defn- http-transport
  [endpoint]
  (let [uri (URI/create endpoint)
        timeout (Duration/ofSeconds 5)
        client (-> (HttpClient/newBuilder) (.connectTimeout timeout) .build)]
    (when-not (and (= "http" (.getScheme uri))
                   (#{"localhost" "127.0.0.1" "[::1]"} (.getHost uri))
                   (nil? (.getUserInfo uri)))
      (throw (ex-info "Expected a loopback HTTP mock endpoint" {})))
    (fn [operation body]
      (let [request (-> (HttpRequest/newBuilder uri)
                        (.timeout timeout)
                        (.header "Content-Type" "application/x-amz-json-1.0")
                        (.header "X-Amz-Target" (str "DynamoDB_20120810." operation))
                        (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body)))
                        .build)
            response (.send client request (HttpResponse$BodyHandlers/ofString StandardCharsets/UTF_8))
            status (.statusCode response)]
        (when-not (<= 200 status 299)
          (throw (ex-info "DynamoDB mock request failed"
                          {:operation operation :status status :body (.body response)})))
        (json/read-str (.body response))))))


(defn client
  "Return (fn [operation request]) for a local endpoint or an in-process
   transport. Operations are AWS names such as GetItem and maps use string keys."
  [{:keys [endpoint transport]}]
  (cond
    (and (fn? transport) (nil? endpoint)) transport
    (and (string? endpoint) (nil? transport)) (http-transport endpoint)
    :else (throw (ex-info "Specify exactly one of :transport or :endpoint" {}))))
