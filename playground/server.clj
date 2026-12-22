(ns server
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.core :as grafir]
    [grafir.pg.core :as pg])
  (:import
    (com.sun.net.httpserver
      HttpExchange
      HttpHandler
      HttpServer)
    (java.io
      IOException)
    (java.net
      InetSocketAddress)
    (java.nio
      ByteBuffer)
    (java.nio.charset
      CharacterCodingException
      StandardCharsets)
    (java.nio.file
      Files
      Path)
    (java.util.concurrent
      ArrayBlockingQueue
      ThreadPoolExecutor
      ThreadPoolExecutor$AbortPolicy
      TimeUnit)))


(set! *warn-on-reflection* true)


(def ^:private players
  [{:id "01" :name "Aria Chen" :league "summit" :privateNote "Qualified for the final"}
   {:id "02" :name "Mateo Ruiz" :league "summit" :privateNote "Reviewed by the judges"}
   {:id "03" :name "Noor Ali" :league "summit" :privateNote "Scorecard pending"}
   {:id "04" :name "Yuki Tanaka" :league "summit" :privateNote "Qualified for the final"}
   {:id "05" :name "Inez Costa" :league "coast" :privateNote "Qualified for the final"}
   {:id "06" :name "Jules Park" :league "coast" :privateNote "Reviewed by the judges"}])


(def ^:private scores {"01" 982 "02" 956 "04" 918 "05" 903 "06" 874})
(def ^:private list-cap 6)
(def ^:private body-cap 8192)


(def ^:private query-opts
  {:max-cost 100
   :timeout-ms 1000
   :limits {:max-doc-bytes body-cap :max-tokens 400 :max-depth 6 :max-aliases 14 :max-errors 8}})


(defn- load-players
  [_ {:keys [league limit]} _]
  (when (and (some? limit) (neg? limit))
    (throw (ex-info "Limit must be zero or greater" {:extensions {:code "BAD_USER_INPUT"}})))
  (->> players
       (filter #(= league (:league %)))
       (take (min list-cap (or limit list-cap)))
       vec))


(defn- load-score
  [_ _ player]
  (scores (:id player)))


(defn- load-scores
  [_ _ batch]
  (mapv #(scores (:id %)) batch))


(defn- schema
  [batch? non-null? pg?]
  (let [fields {:id {:type [:non-null :ID] :pg/type :text}
                :name {:type [:non-null :String] :pg/type :text}
                :score (cond-> {:type (if non-null? [:non-null :Int] :Int)
                                :pg/type :int4}
                         (and (not pg?) batch?) (assoc :batch-resolve load-scores)
                         (and (not pg?) (not batch?)) (assoc :resolve load-score))
                :privateNote {:type :String :pg/column :private_note :pg/type :text
                              :auth [:or [:role :staff] [:self :id]] :on-deny :mask}}
        player-field (cond-> {:type [:list :Player]
                              :args {:league {:type [:non-null :String]}
                                     :limit {:type :Int}}
                              :max list-cap}
                       pg? (assoc :adapter :pg :pg/args {:league :league})
                       (not pg?) (assoc :resolve load-players))]
    (grafir/compile-schema
      (cond-> {:introspection? false
               :types {:Query {:fields {:players player-field}}
                       :Player (cond-> {:fields fields}
                                 pg? (assoc :adapter :pg :pg/table :leaderboard
                                            :pg/pk :id :pg/pk-type :text
                                            :pg/columns {:league :text}))}}
        pg? (assoc :adapters {:pg (pg/adapter)})))))


(def ^:private memory-schemas
  (into {} (for [batch? [false true] non-null? [false true]]
             [[batch? non-null?] (schema batch? non-null? false)])))


(def ^:private pg-schemas
  {false (schema false false true)
   true (schema false true true)})


(defn- offline-sql
  [query opts non-null?]
  (try
    (let [plan (grafir/explain (pg-schemas non-null?) query opts)]
      {:statements (into []
                         (keep (fn [{:step/keys [path] [sql & params] :pg/sql}]
                                 (when sql
                                   {:path path :sql sql :parameters (vec params)})))
                         (:plan/steps plan))})
    (catch clojure.lang.ExceptionInfo e
      {:error (if (:grafir/public? (ex-data e))
                (ex-message e)
                "The PostgreSQL preview could not be compiled.")})))


(defn- run-query
  [query batch? non-null? staff?]
  (let [opts (assoc query-opts :ctx {:user-id "01" :roles (if staff? #{:staff} #{})})
        result (grafir/analyze (memory-schemas [batch? non-null?]) query opts)]
    (assoc result :postgres (when (:report result)
                              (offline-sql query opts non-null?)))))


(def ^:private assets
  {"/" ["text/html" "index.html"]
   "/app.css" ["text/css" "app.css"]
   "/app.js" ["text/javascript" "app.js"]})


(defn- send!
  [^HttpExchange exchange status content-type ^bytes body]
  (let [headers (.getResponseHeaders exchange)]
    (.set headers "Content-Type" (str content-type "; charset=utf-8"))
    (.set headers "Cache-Control" "no-store")
    (.set headers "X-Content-Type-Options" "nosniff")
    (.set headers "Referrer-Policy" "no-referrer")
    (.set headers "Content-Security-Policy"
          (str "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; "
               "frame-ancestors 'none'; base-uri 'none'; form-action 'none'")))
  (.sendResponseHeaders exchange status (if (zero? (alength body)) -1 (alength body)))
  (when (pos? (alength body))
    (with-open [out (.getResponseBody exchange)]
      (.write out body))))


(defn- send-json!
  [exchange status data]
  (send! exchange status "application/json"
         (.getBytes (json/write-str data :key-fn #(if (keyword? %) (subs (str %) 1) (str %)))
                    StandardCharsets/UTF_8)))


(defn- reject!
  [status message]
  (throw (ex-info message {:http-status status})))


(defn- read-query
  [^HttpExchange exchange]
  (let [headers (.getRequestHeaders exchange)]
    (when-not (some-> (.getFirst headers "Content-Type")
                      (str/split #";" 2) first str/trim str/lower-case (= "application/graphql"))
      (reject! 415 "Send the query as application/graphql."))
    (when-let [declared (.getFirst headers "Content-Length")]
      (let [n (parse-long (str/trim declared))]
        (when (or (nil? n) (neg? n))
          (reject! 400 "Invalid Content-Length header."))
        (when (> n body-cap)
          (reject! 413 "Query exceeds 8 KiB."))))
    (let [body (.readNBytes (.getRequestBody exchange) (inc body-cap))]
      (when (> (alength body) body-cap)
        (reject! 413 "Query exceeds 8 KiB."))
      (try
        (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap body)))
        (catch CharacterCodingException _
          (reject! 400 "Query must be UTF-8."))))))


(defn- handle-run!
  [^HttpExchange exchange settings]
  (let [[_ batch non-null staff] (when settings
                                   (re-matches #"batch=([01])&nonNull=([01])&staff=([01])" settings))]
    (when-not batch
      (reject! 400 "Invalid playground options."))
    (send-json! exchange 200 (run-query (read-query exchange) (= "1" batch) (= "1" non-null) (= "1" staff)))))


(defn- serve!
  [hosts files ^HttpExchange exchange]
  (try
    (let [headers (.getRequestHeaders exchange)
          host-values (.get headers "Host")
          host (.getFirst headers "Host")
          origins (.get headers "Origin")
          uri (.getRequestURI exchange)
          path (.getRawPath uri)
          method (.getRequestMethod exchange)]
      (when-not (and (= 1 (count host-values)) (contains? hosts host))
        (reject! 403 "Use the loopback URL shown by the server."))
      (when (and origins (not= [(str "http://" host)] (vec origins)))
        (reject! 403 "Cross-origin requests are disabled."))
      (cond
        (= "/api/run" path)
        (if (= "POST" method)
          (handle-run! exchange (.getRawQuery uri))
          (do
            (.set (.getResponseHeaders exchange) "Allow" "POST")
            (reject! 405 "Use POST to run a query.")))

        (contains? files path)
        (if (= "GET" method)
          (let [[mime bytes] (files path)]
            (send! exchange 200 mime bytes))
          (do
            (.set (.getResponseHeaders exchange) "Allow" "GET")
            (reject! 405 "Use GET to read playground assets.")))

        :else
        (reject! 404 "Route not found.")))
    (catch IOException _)
    (catch Exception e
      (try
        (if-let [status (:http-status (ex-data e))]
          (send-json! exchange status {:error (ex-message e)})
          (send-json! exchange 500 {:error "The playground could not complete the request."}))
        (catch IOException _)))
    (finally
      (.close exchange))))


(defn- start!
  [port]
  (doseq [[prop value] {"jdk.httpserver.maxConnections" "32"
                        "sun.net.httpserver.maxReqHeaderSize" "8192"
                        "sun.net.httpserver.maxReqTime" "5"
                        "sun.net.httpserver.maxRspTime" "5"}]
    (System/setProperty prop value))
  (let [files (into {} (map (fn [[route [mime file]]]
                              [route [mime (Files/readAllBytes (Path/of "playground" (into-array String [file])))]]))
                    assets)
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 16)
        port (.getPort (.getAddress server))
        hosts #{(str "127.0.0.1:" port) (str "localhost:" port)}
        executor (ThreadPoolExecutor. 4 4 0 TimeUnit/MILLISECONDS
                                      (ArrayBlockingQueue. 16) (ThreadPoolExecutor$AbortPolicy.))]
    (.createContext server "/" (reify HttpHandler
                                 (handle [_ exchange] (serve! hosts files exchange))))
    (.setExecutor server executor)
    (.start server)
    (println (str "grafir Playground at http://127.0.0.1:" port))))


(let [[port & rest-args] *command-line-args*
      port (if port (parse-long port) 8765)]
  (when-not (and (empty? rest-args) port (<= 0 port 65535))
    (throw (IllegalArgumentException. "Usage: clojure -M playground/server.clj [port]")))
  (start! (int port)))
