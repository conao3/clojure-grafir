# Serve GraphQL over HTTP

`grafir.core/ring-handler` turns a compiled schema into a Ring handler. This guide starts with a JSON endpoint, limits it to registered operations, and then configures it for Apollo Client.

Run the Clojure blocks in order in a REPL started with `clojure -M` at the repository root. They call the handler as a function, so no server is needed.

## Create a handler

`:context-fn` builds the execution `ctx` from the Ring request. Authorization rules and resolvers read the principal from `ctx`, so derive it from verified credentials such as a session.

```clojure
(require '[clojure.data.json :as json]
         '[clojure.string :as str]
         '[grafir.core :as grafir]
         '[grafir.http :as http])

(def schema
  (grafir/compile-schema
    {:types
     {:Query {:fields
              {:me {:type :Player
                    :resolve (fn [ctx _ _] {:id (:user-id ctx) :score 42})}
               :top {:type [:list :Player]
                     :args {:limit {:type :Int :default 3}}
                     :max 10
                     :resolve (fn [_ {:keys [limit]} _]
                                (mapv (fn [n] {:id (str n) :score (- 100 n)})
                                      (range limit)))}}}
      :Player {:fields {:id {:type [:non-null :ID]}
                        :score {:type :Int}}}}}))

(defn context [request]
  {:user-id (get-in request [:session :user-id])})

(def handler
  (grafir/ring-handler {:schema schema
                        :context-fn context
                        :max-cost 100
                        :timeout-ms 2000}))

(defn post [handler body]
  (let [response (handler {:request-method :post
                           :headers {"content-type" "application/json"
                                     "accept" "application/json"}
                           :session {:user-id "ada"}
                           :body (json/write-str body)})]
    (assoc response :json (json/read-str (:body response) :key-fn keyword))))

(def answer (post handler {:query "{ me { id score } }"}))
(prn (:status answer) (:json answer))
(assert (= {:data {:me {:id "ada" :score 42}}} (:json answer)))
```

```edn
200 {:data {:me {:id "ada", :score 42}}}
```

`POST` accepts `application/json` and `application/graphql`. `GET` accepts queries through the `query`, `variables`, and `operationName` parameters and rejects mutations with HTTP 405.

## Let middleware decode the body

A `:body` that Ring middleware already decoded into a map works in both request dialects. The handler limits only the bodies it reads, so set the size limit in that middleware. `:max-body-bytes` (default 1 MiB) covers every other body.

```clojure
(def decoded
  (handler {:request-method :post
            :headers {"content-type" "application/json"}
            :session {:user-id "lin"}
            :body {"query" "{ me { id } }"}}))

(assert (= {"data" {"me" {"id" "lin"}}} (json/read-str (:body decoded))))
```

## Accept only registered operations

A trusted store validates each operation when the server starts. Clients send `documentId`, and `:trusted-only? true` rejects every other document.

```clojure
(def store
  (grafir/trusted-store schema
                        {:board/top "query Top($n: Int) { top(limit: $n) { id score } }"}
                        {:limits {:max-depth 4}}))

(def trusted-handler
  (grafir/ring-handler {:schema schema :trusted-store store :trusted-only? true}))

(def top (post trusted-handler {:documentId "board/top" :variables {:n 1}}))
(assert (= {:data {:top [{:id "0" :score 100}]}} (:json top)))

(def ad-hoc (post trusted-handler {:query "{ me { id } }"}))
(assert (= "UNTRUSTED_DOCUMENT"
           (get-in ad-hoc [:json :errors 0 :extensions :code])))
```

IDs keep their namespace: `:board/top` resolves as `"board/top"`. The SHA-256 hash of the document text also resolves it.

## Serve Apollo Client

`:request-dialect :apollo` validates requests as Apollo Server does, and `:apq` registers automatic persisted queries. `:csrf-prevention` rejects requests that a browser can send across sites without a preflight.

```clojure
(def apollo-handler
  (grafir/ring-handler {:schema schema
                        :request-dialect :apollo
                        :csrf-prevention true
                        :apq {:cache (http/apq-cache-atom)
                              :max-entries 500
                              :max-entry-bytes 16384}}))

(def query "{ top(limit: 1) { id } }")

(def query-hash
  (->> (.digest (java.security.MessageDigest/getInstance "SHA-256")
                (.getBytes ^String query "UTF-8"))
       (map #(format "%02x" %))
       str/join))

(def persisted {:extensions {:persistedQuery {:version 1 :sha256Hash query-hash}}})

(assert (= "PERSISTED_QUERY_NOT_FOUND"
           (get-in (post apollo-handler persisted) [:json :errors 0 :extensions :code])))
(assert (= {:data {:top [{:id "0"}]}}
           (:json (post apollo-handler (assoc persisted :query query)))))
(assert (= {:data {:top [{:id "0"}]}}
           (:json (post apollo-handler persisted))))
```

A query larger than `:max-entry-bytes` runs without being stored. Add `:trusted-only? true` when persisted queries must come from the trusted store.

## Inspect the plan before execution

`wrap-plan` plans the request and attaches `:grafir/plan`, `:grafir/cost-bound`, and `:grafir/ctx` before your middleware runs. `ring-handler` then executes that plan.

```clojure
(def seen (atom nil))

(defn record-cost [next-handler]
  (fn [request]
    (reset! seen (:grafir/cost-bound request))
    (next-handler request)))

(def planned-handler
  (let [opts {:schema schema :context-fn context}]
    ((grafir/wrap-plan schema opts)
     (record-cost (grafir/ring-handler opts)))))

(post planned-handler {:query "{ me { id score } }"})
(assert (pos-int? @seen))
```

## HTTP status

| Response | Status |
|---|---|
| Result with `data`, including partial errors | 200 |
| Request error in `application/json` | 200, or `:request-error-status` |
| Request error in `application/graphql-response+json` | 400, or `:request-error-status` |
| Unexpected exception | 500 |
| Rejected HTTP request | 400, 405, 406, 413, or 415 |

[Errors](errors.md) lists the code of each response. [Architecture](architecture.md#http-grafirhttp) specifies batching, content negotiation, per-request timeouts, and response formatting.
