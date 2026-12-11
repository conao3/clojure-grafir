(ns grafir.http
  "Ring-compatible GraphQL-over-HTTP handler and pre-execution planning middleware.

   Supports POST (application/json and application/graphql, rejecting any other
   Content-Type with HTTP 415 and bodies over :max-body-bytes with HTTP 413) and
   GET (rejecting Mutations with HTTP 405), content negotiation for
   application/graphql-response+json and application/json, Trusted Documents,
   static cost limits, and exposing the computed Plan IR + cost bound to Ring
   middleware before execution."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.exec :as exec]
    [grafir.plan :as plan])
  (:import
    (java.io
      ByteArrayOutputStream
      InputStream
      Reader)
    (java.net
      URLDecoder)
    (java.nio.charset
      StandardCharsets)))


;; ---------------------------------------------------------------------------
;; Header & Content Negotiation Helpers
;; ---------------------------------------------------------------------------

(defn- get-header
  [request header-name]
  (let [target (str/lower-case header-name)]
    (some (fn [[k v]]
            (when (= target (str/lower-case (name k)))
              v))
          (:headers request))))


(defn- negotiate-media-type
  "Determines response media type according to GraphQL-over-HTTP content
   negotiation: returns :graphql-response+json or :json."
  [request]
  (let [accept (some-> (get-header request "accept") str/lower-case)]
    (cond
      (str/blank? accept) :graphql-response+json
      (str/includes? accept "application/graphql-response+json") :graphql-response+json
      (str/includes? accept "application/json") :json
      :else :graphql-response+json)))


(defn- content-type-header
  [media-type]
  (case media-type
    :json "application/json; charset=utf-8"
    "application/graphql-response+json; charset=utf-8"))


(defn- json-response
  [status media-type body-map]
  {:status status
   :headers {"content-type" (content-type-header media-type)}
   :body (json/write-str body-map)})


;; ---------------------------------------------------------------------------
;; Request Parsing Helpers
;; ---------------------------------------------------------------------------

(defn- decode-query-string
  [qs]
  (if (str/blank? qs)
    {}
    (reduce (fn [acc pair]
              (if (str/blank? pair)
                acc
                (let [[k v] (str/split pair #"=" 2)
                      dk (URLDecoder/decode ^String k StandardCharsets/UTF_8)
                      dv (if (some? v)
                           (URLDecoder/decode ^String v StandardCharsets/UTF_8)
                           "")]
                  (assoc acc dk dv))))
            {}
            (str/split qs #"&"))))


(defn- request-query-params
  [request]
  (merge (decode-query-string (:query-string request))
         (into {} (map (fn [[k v]] [(name k) v])) (:query-params request))))


(def default-max-body-bytes
  "Default maximum request body size in bytes (1 MiB)."
  1048576)


(defn- payload-too-large
  [max-bytes]
  (ex-info (str "Request body exceeds the maximum of " max-bytes " bytes")
           {:grafir/error-kind :payload-too-large
            :grafir/http-status 413
            :grafir/public? true
            :extensions {:code "PAYLOAD_TOO_LARGE"}}))


(defn- check-string-size!
  [^String s max-bytes]
  (when (> (alength (.getBytes s StandardCharsets/UTF_8)) (long max-bytes))
    (throw (payload-too-large max-bytes)))
  s)


(defn- read-input-stream-limited
  [^InputStream in max-bytes]
  (let [limit (long max-bytes)
        out (ByteArrayOutputStream.)
        buf (byte-array 8192)]
    (loop [total 0]
      (let [n (.read in buf)]
        (if (neg? n)
          (String. (.toByteArray out) StandardCharsets/UTF_8)
          (let [total (+ total n)]
            (when (> total limit)
              (throw (payload-too-large max-bytes)))
            (.write out buf 0 n)
            (recur total)))))))


(defn- read-reader-limited
  [^Reader in max-bytes]
  (let [limit (long max-bytes)
        sb (StringBuilder.)
        buf (char-array 8192)]
    (loop []
      (let [n (.read in buf)]
        (if (neg? n)
          (check-string-size! (.toString sb) max-bytes)
          (do
            (.append sb buf 0 n)
            ;; Each char encodes to at least one UTF-8 byte.
            (when (> (.length sb) limit)
              (throw (payload-too-large max-bytes)))
            (recur)))))))


(defn- read-body-string
  [body max-bytes]
  (cond
    (nil? body) ""
    (string? body) (check-string-size! body max-bytes)
    (instance? InputStream body) (read-input-stream-limited body max-bytes)
    (instance? Reader body) (read-reader-limited body max-bytes)
    :else (check-string-size! (str body) max-bytes)))


(defn- media-type
  "Returns the lower-cased media type of a Content-Type header without parameters."
  [content-type]
  (when (string? content-type)
    (let [mt (str/trim (first (str/split content-type #";" 2)))]
      (when-not (str/blank? mt)
        (str/lower-case mt)))))


(defn- parse-json-strict
  [s context-label]
  (try
    (json/read-str s)
    (catch Exception _
      (throw (ex-info (str "Malformed JSON in " context-label)
                      {:grafir/error-kind :malformed-json
                       :grafir/http-status 400
                       :grafir/public? true})))))


(defn- parse-graphql-request
  "Extracts {:query :variables :operation-name :document-id} from a Ring request.
   Throws ex-info with :grafir/http-status on malformed HTTP input."
  [request max-body-bytes]
  (let [method (:request-method request)
        qparams (request-query-params request)]
    (case method
      :get
      (let [raw-vars (get qparams "variables")
            vars (when-not (str/blank? raw-vars)
                   (let [parsed (parse-json-strict raw-vars "variables query parameter")]
                     (when-not (map? parsed)
                       (throw (ex-info "GraphQL variables must be a JSON object"
                                       {:grafir/error-kind :malformed-json
                                        :grafir/http-status 400
                                        :grafir/public? true})))
                     parsed))]
        {:query (get qparams "query")
         :variables vars
         :operation-name (get qparams "operationName")
         :document-id (get qparams "documentId")})

      :post
      (let [ct (media-type (get-header request "content-type"))
            body (:body request)]
        (when-not (contains? #{"application/json" "application/graphql"} ct)
          (throw (ex-info "POST requests require Content-Type application/json or application/graphql"
                          {:grafir/error-kind :unsupported-media-type
                           :grafir/http-status 415
                           :grafir/public? true
                           :extensions {:code "UNSUPPORTED_MEDIA_TYPE"}})))
        (cond
          (= ct "application/graphql")
          (let [raw-vars (get qparams "variables")
                vars (when-not (str/blank? raw-vars)
                       (parse-json-strict raw-vars "variables query parameter"))]
            {:query (read-body-string body max-body-bytes)
             :variables vars
             :operation-name (get qparams "operationName")
             :document-id (get qparams "documentId")})

          (map? body)
          (let [m (into {} (map (fn [[k v]] [(name k) v])) body)]
            {:query (get m "query")
             :variables (get m "variables")
             :operation-name (or (get m "operationName") (get qparams "operationName"))
             :document-id (or (get m "documentId")
                              (get-in m ["extensions" "persistedQuery" "sha256Hash"]))})

          :else
          (let [body-str (read-body-string body max-body-bytes)]
            (when (str/blank? body-str)
              (throw (ex-info "Empty GraphQL request body"
                              {:grafir/error-kind :malformed-json
                               :grafir/http-status 400
                               :grafir/public? true})))
            (let [parsed (parse-json-strict body-str "request body")]
              (when-not (map? parsed)
                (throw (ex-info "GraphQL request body must be a JSON object"
                                {:grafir/error-kind :malformed-json
                                 :grafir/http-status 400
                                 :grafir/public? true})))
              (let [vars (get parsed "variables")]
                (when (and (some? vars) (not (map? vars)))
                  (throw (ex-info "GraphQL variables must be a JSON object"
                                  {:grafir/error-kind :malformed-json
                                   :grafir/http-status 400
                                   :grafir/public? true})))
                {:query (get parsed "query")
                 :variables vars
                 :operation-name (or (get parsed "operationName") (get qparams "operationName"))
                 :document-id (or (get parsed "documentId")
                                  (get-in parsed ["extensions" "persistedQuery" "sha256Hash"]))})))))

      (throw (ex-info (str "HTTP method " (str/upper-case (name (or method :unknown))) " not allowed")
                      {:grafir/error-kind :method-not-allowed
                       :grafir/http-status 405
                       :grafir/public? true})))))


(defn- resolve-document-input
  [{:keys [trusted-store trusted-only?]} {:keys [query document-id]}]
  (cond
    (some? document-id)
    (if trusted-store
      (plan/resolve-trusted trusted-store document-id)
      (throw (ex-info "Trusted documents store is not configured"
                      {:grafir/error-kind :untrusted-document
                       :grafir/public? true
                       :extensions {:code "UNTRUSTED_DOCUMENT"}})))

    trusted-only?
    (throw (ex-info "Ad-hoc queries are not allowed; provide a registered documentId"
                    {:grafir/error-kind :untrusted-document
                     :grafir/public? true
                     :extensions {:code "UNTRUSTED_DOCUMENT"}}))

    (and (string? query) (not (str/blank? query)))
    query

    :else
    (throw (ex-info "Missing GraphQL query"
                    {:grafir/error-kind :syntax
                     :grafir/public? true}))))


(defn- error-response-from-throwable
  "Builds the HTTP error response for a request-level exception. Unexpected
   exceptions are masked, reported to on-error, and answered with HTTP 500."
  [media-type on-error ^Throwable t]
  (let [data (ex-data t)
        explicit-status (:grafir/http-status data)
        [errors public?] (exec/format-request-errors t)
        status (cond
                 (some? explicit-status) explicit-status
                 (not public?) 500
                 (= :json media-type) 200
                 :else 400)]
    (when-not public?
      (exec/report-error! on-error t {:phase :http}))
    (json-response status media-type {:errors errors})))


(defn- result-status
  "HTTP status for an execution result: 200 when data is present, otherwise
   500 for internal errors and the GraphQL-over-HTTP request error status."
  [media-type result]
  (cond
    (contains? result :data) 200
    (some #(= "INTERNAL_SERVER_ERROR" (get-in % [:extensions :code])) (:errors result)) 500
    (= :json media-type) 200
    :else 400))


(defn- compute-request-plan
  [schema {:keys [trusted-store trusted-only? max-cost limits timeout-ms context-fn on-plan max-body-bytes]} request]
  (let [gql-req (parse-graphql-request request (or max-body-bytes default-max-body-bytes))
        doc-input (resolve-document-input {:trusted-store trusted-store
                                           :trusted-only? trusted-only?}
                                          gql-req)
        ctx (if (fn? context-fn) (context-fn request) {})
        deadline-ns (when (some? timeout-ms)
                      (+ (System/nanoTime) (* (long timeout-ms) 1000000)))
        compiled-plan (plan/explain schema doc-input
                                    {:variables (:variables gql-req)
                                     :operation-name (:operation-name gql-req)
                                     :ctx ctx
                                     :limits limits
                                     :max-cost max-cost
                                     :deadline-ns deadline-ns})]
    (when (and (= :get (:request-method request))
               (= :mutation (get-in compiled-plan [:plan/operation :type])))
      (throw (ex-info "Mutations are not allowed over HTTP GET"
                      {:grafir/error-kind :method-not-allowed
                       :grafir/http-status 405
                       :grafir/public? true
                       :extensions {:code "METHOD_NOT_ALLOWED"}})))
    (let [enriched-req (assoc request
                              :grafir/plan compiled-plan
                              :grafir/cost-bound (:plan/cost-bound compiled-plan)
                              :grafir/ctx ctx
                              :grafir/request gql-req)]
      (when (fn? on-plan)
        (on-plan enriched-req compiled-plan))
      enriched-req)))


;; ---------------------------------------------------------------------------
;; Public Ring Middleware & Handler
;; ---------------------------------------------------------------------------

(defn wrap-plan
  "Ring middleware that parses the incoming GraphQL request, computes the
   deterministic Plan IR and static cost bound before execution, attaches
   :grafir/plan and :grafir/cost-bound to the request map, and invokes
   optional (:on-plan opts)."
  ([schema]
   (wrap-plan schema {}))
  ([schema opts]
   (fn [handler]
     (fn [request]
       (let [media-type (negotiate-media-type request)]
         (try
           (let [enriched (compute-request-plan schema opts request)]
             (handler enriched))
           (catch Exception t
             (error-response-from-throwable media-type (:on-error opts) t))))))))


(defn ring-handler
  "Creates a Ring-compatible GraphQL-over-HTTP handler.

   Options:
   - :schema        compiled Grafir schema (required)
   - :trusted-store optional grafir.plan/trusted-store
   - :trusted-only? when true, reject ad-hoc queries not in :trusted-store
   - :max-cost      optional maximum allowed static cost bound
   - :limits        optional DoS limits map
   - :timeout-ms    optional per-request timeout in milliseconds
   - :context-fn    optional (fn [request] ctx-map)
   - :adapter-ctx   optional static context merged for data-source adapters
   - :adapter-ctx-fn optional (fn [request ctx] adapter-ctx-map), merged over :adapter-ctx
   - :max-body-bytes maximum request body size (default 1 MiB, HTTP 413 beyond it)
   - :on-event      optional telemetry callback (fn [event-map] ...)
   - :on-error      optional callback (fn [{:keys [throwable path step phase]}] ...)
                    for unexpected exceptions that are masked
   - :wrap-mutation optional (fn [ctx field-info thunk] ...) wrapping each root
                    mutation field (see grafir.exec/execute)
   - :on-plan       optional pre-execution hook (fn [request plan] ...)

   POST requests must use Content-Type application/json or application/graphql
   (HTTP 415 otherwise), which keeps simple cross-site form posts out."
  [{:keys [schema timeout-ms on-event on-error adapter-ctx adapter-ctx-fn wrap-mutation] :as opts}]
  (fn [request]
    (let [media-type (negotiate-media-type request)]
      (try
        (let [enriched (if (contains? request :grafir/plan)
                         request
                         (compute-request-plan schema opts request))
              compiled-plan (:grafir/plan enriched)
              ctx (or (:grafir/ctx enriched)
                      (when (fn? (:context-fn opts))
                        ((:context-fn opts) enriched))
                      {})
              adapter-ctx (merge adapter-ctx
                                 (when (fn? adapter-ctx-fn)
                                   (adapter-ctx-fn enriched ctx)))
              exec-result (exec/execute schema compiled-plan
                                        {:ctx ctx
                                         :timeout-ms timeout-ms
                                         :on-event on-event
                                         :on-error on-error
                                         :wrap-mutation wrap-mutation
                                         :adapter-ctx adapter-ctx})]
          (json-response (result-status media-type exec-result) media-type exec-result))
        (catch Exception t
          (error-response-from-throwable media-type on-error t))))))
