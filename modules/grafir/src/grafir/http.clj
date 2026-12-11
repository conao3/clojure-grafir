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


(defn- parse-q
  [s]
  (try
    (let [q (Double/parseDouble (str/trim s))]
      (if (and (>= q 0.0) (<= q 1.0)) q 0.0))
    (catch NumberFormatException _ 0.0)))


(defn parse-accept
  "Parses an Accept header into media ranges [{:type :subtype :q}] (lower
   case, q defaulting to 1.0). Malformed ranges are skipped."
  [accept]
  (into []
        (keep (fn [part]
                (let [[range & params] (map str/trim (str/split part #";"))
                      [t st] (str/split (str/lower-case (or range "")) #"/" 2)]
                  (when (and (not (str/blank? t)) (not (str/blank? st)))
                    {:type t
                     :subtype st
                     :q (or (some (fn [p]
                                    (let [[k v] (map str/trim (str/split p #"=" 2))]
                                      (when (and (= "q" (str/lower-case k)) (some? v))
                                        (parse-q v))))
                                  params)
                            1.0)}))))
        (str/split accept #",")))


(defn- range-match
  "Returns [specificity q] of the most specific media range in ranges matching
   type/subtype, or nil when none matches."
  [ranges ^String t ^String st]
  (->> ranges
       (keep (fn [{rt :type rst :subtype q :q}]
               (cond
                 (and (= rt t) (= rst st)) [2 q]
                 (and (= rt t) (= rst "*")) [1 q]
                 (and (= rt "*") (= rst "*")) [0 q]
                 :else nil)))
       (sort-by first >)
       first))


(def ^:private supported-media-types
  "Supported response media types in server preference order."
  [[:graphql-response+json "application" "graphql-response+json"]
   [:json "application" "json"]])


(defn negotiate-media-type
  "Determines the response media type by GraphQL-over-HTTP content
   negotiation over the Accept header: each supported type takes the q value
   of its most specific matching media range, and the highest q wins (ties go
   to the more specific match, then to application/graphql-response+json).
   A missing Accept header, or one excluding both types (q=0 or no match),
   yields :graphql-response+json."
  [request]
  (let [accept (get-header request "accept")]
    (if (str/blank? accept)
      :graphql-response+json
      (let [ranges (parse-accept accept)
            candidates (keep (fn [[idx [k t st]]]
                               (when-let [[spec q] (range-match ranges t st)]
                                 (when (pos? (double q))
                                   {:media k :q q :spec spec :pref (- (long idx))})))
                             (map-indexed vector supported-media-types))]
        (if (seq candidates)
          (:media (last (sort-by (juxt :q :spec :pref) candidates)))
          :graphql-response+json)))))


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


(defn- bad-request
  ([message]
   (bad-request message nil))
  ([message code]
   (ex-info message (cond-> {:grafir/error-kind :malformed-json
                             :grafir/http-status 400
                             :grafir/public? true}
                      code (assoc :extensions {:code code})))))


(defn- json-request->gql
  "Builds a GraphQL request map from a decoded JSON request object (string or
   keyword keys). documentId and the Apollo APQ hash
   (extensions.persistedQuery.sha256Hash) are kept apart."
  [m qparams]
  (let [m (into {} (map (fn [[k v]] [(name k) v])) m)
        ext (get m "extensions")
        ext (if (map? ext) (into {} (map (fn [[k v]] [(name k) v])) ext) {})
        pq (get ext "persistedQuery")
        pq-hash (when (map? pq)
                  (some (fn [[k v]] (when (= "sha256Hash" (name k)) v)) pq))
        vars (get m "variables")]
    (when (and (some? vars) (not (map? vars)))
      (throw (bad-request "GraphQL variables must be a JSON object")))
    {:query (get m "query")
     :variables vars
     :operation-name (or (get m "operationName") (get qparams "operationName"))
     :document-id (get m "documentId")
     :persisted-hash pq-hash}))


(defn- check-batch!
  [batch max-batch-size]
  (when (empty? batch)
    (throw (bad-request "Batched GraphQL request must contain at least one operation" "BAD_USER_INPUT")))
  (when (> (count batch) (long max-batch-size))
    (throw (bad-request (str "Batched GraphQL request exceeds the maximum of " max-batch-size " operations")
                        "BATCH_LIMIT_EXCEEDED")))
  (doseq [item batch]
    (when-not (map? item)
      (throw (bad-request "Each batched GraphQL request must be a JSON object"))))
  batch)


(def default-max-batch-size
  "Default maximum number of operations in one batched HTTP request."
  10)


(defn- parse-graphql-request
  "Extracts {:query :variables :operation-name :document-id :persisted-hash}
   from a Ring request, or {:batch [request ...]} for a JSON array body when
   batching is enabled. Throws ex-info with :grafir/http-status on malformed
   HTTP input."
  [request {:keys [max-body-bytes allow-batch? max-batch-size]}]
  (let [method (:request-method request)
        qparams (request-query-params request)
        max-body-bytes (or max-body-bytes default-max-body-bytes)
        max-batch-size (or max-batch-size default-max-batch-size)]
    (case method
      :get
      (let [raw-vars (get qparams "variables")
            vars (when-not (str/blank? raw-vars)
                   (let [parsed (parse-json-strict raw-vars "variables query parameter")]
                     (when-not (map? parsed)
                       (throw (bad-request "GraphQL variables must be a JSON object")))
                     parsed))
            raw-ext (get qparams "extensions")
            ext (when-not (str/blank? raw-ext)
                  (let [parsed (parse-json-strict raw-ext "extensions query parameter")]
                    (when-not (map? parsed)
                      (throw (bad-request "GraphQL extensions must be a JSON object")))
                    parsed))]
        (-> (json-request->gql (cond-> {"query" (get qparams "query")
                                        "documentId" (get qparams "documentId")}
                                 ext (assoc "extensions" ext))
                               qparams)
            (assoc :variables vars)))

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
          (json-request->gql body qparams)

          (and allow-batch? (sequential? body))
          {:batch (mapv #(json-request->gql % qparams) (check-batch! (vec body) max-batch-size))}

          :else
          (let [body-str (read-body-string body max-body-bytes)]
            (when (str/blank? body-str)
              (throw (bad-request "Empty GraphQL request body")))
            (let [parsed (parse-json-strict body-str "request body")]
              (cond
                (map? parsed)
                (json-request->gql parsed qparams)

                (and allow-batch? (sequential? parsed))
                {:batch (mapv #(json-request->gql % qparams) (check-batch! (vec parsed) max-batch-size))}

                :else
                (throw (bad-request (if allow-batch?
                                      "GraphQL request body must be a JSON object or array"
                                      "GraphQL request body must be a JSON object"))))))))

      (throw (ex-info (str "HTTP method " (str/upper-case (name (or method :unknown))) " not allowed")
                      {:grafir/error-kind :method-not-allowed
                       :grafir/http-status 405
                       :grafir/public? true})))))


(defn- untrusted
  [message]
  (ex-info message {:grafir/error-kind :untrusted-document
                    :grafir/public? true
                    :extensions {:code "UNTRUSTED_DOCUMENT"}}))


(defn- resolve-document-input
  "Resolves the document to plan:

   - documentId: the registered entry, or UNTRUSTED_DOCUMENT.
   - Apollo APQ hash (extensions.persistedQuery.sha256Hash): the registered
     entry; when unregistered, PERSISTED_QUERY_NOT_FOUND if no query was sent
     (the Apollo APQ signal to retry with the full query), otherwise the
     accompanying query unless :trusted-only? (UNTRUSTED_DOCUMENT).
   - otherwise the ad-hoc query, unless :trusted-only?."
  [{:keys [trusted-store trusted-only?]} {:keys [query document-id persisted-hash]}]
  (let [has-query? (and (string? query) (not (str/blank? query)))]
    (cond
      (some? document-id)
      (if trusted-store
        (plan/resolve-trusted trusted-store document-id)
        (throw (untrusted "Trusted documents store is not configured")))

      (some? persisted-hash)
      (or (when trusted-store
            (plan/find-trusted trusted-store persisted-hash))
          (cond
            (not has-query?)
            (throw (ex-info "PersistedQueryNotFound"
                            {:grafir/error-kind :untrusted-document
                             :grafir/public? true
                             :extensions {:code "PERSISTED_QUERY_NOT_FOUND"}}))

            trusted-only?
            (throw (untrusted (str "Untrusted GraphQL document: " (pr-str persisted-hash))))

            :else
            query))

      trusted-only?
      (throw (untrusted "Ad-hoc queries are not allowed; provide a registered documentId"))

      has-query?
      query

      :else
      (throw (ex-info "Missing GraphQL query"
                      {:grafir/error-kind :syntax
                       :grafir/public? true})))))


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


(defn- deadline-from
  [timeout-ms]
  (when (some? timeout-ms)
    (+ (System/nanoTime) (* (long timeout-ms) 1000000))))


(defn- request-timeout-ms
  "Resolves the timeout budget for one request. Precedence: a non-nil result
   of (:timeout-ms-fn opts), then :grafir/timeout-ms on the Ring request,
   then the static (:timeout-ms opts)."
  [{:keys [timeout-ms timeout-ms-fn]} request]
  (let [dynamic (when (fn? timeout-ms-fn) (timeout-ms-fn request))]
    (cond
      (some? dynamic) dynamic
      (some? (:grafir/timeout-ms request)) (:grafir/timeout-ms request)
      :else timeout-ms)))


(defn- plan-gql-request
  [schema {:keys [trusted-store trusted-only? max-cost limits]} request gql-req ctx deadline-ns]
  (let [doc-input (resolve-document-input {:trusted-store trusted-store
                                           :trusted-only? trusted-only?}
                                          gql-req)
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
    compiled-plan))


(defn- compute-batch-plans
  "Plans every operation of a batch before any runs. An operation whose
   planning fails keeps its error in place; the summed static cost bound of
   the planned operations must not exceed :max-cost."
  [schema {:keys [max-cost on-plan] :as opts} request gql-reqs ctx deadline-ns]
  (let [entries (mapv (fn [gql-req]
                        (try
                          {:request gql-req
                           :plan (plan-gql-request schema opts request gql-req ctx deadline-ns)}
                          (catch Exception t
                            {:request gql-req :error t})))
                      gql-reqs)
        total (reduce + 0 (keep #(get-in % [:plan :plan/cost-bound]) entries))]
    (when (and (some? max-cost) (> (long total) (long max-cost)))
      (throw (ex-info (str "Batched query cost " total " exceeds maximum allowed cost of " max-cost)
                      {:grafir/error-kind :cost-limit
                       :grafir/http-status 400
                       :grafir/public? true
                       :extensions {:code "COST_LIMIT_EXCEEDED"
                                    :costBound total
                                    :maxCost max-cost}})))
    (let [enriched (assoc request
                          :grafir/batch entries
                          :grafir/cost-bound total
                          :grafir/ctx ctx
                          :grafir/deadline-ns deadline-ns)]
      (when (fn? on-plan)
        (doseq [{p :plan} entries
                :when p]
          (on-plan enriched p)))
      enriched)))


(defn- compute-request-plan
  [schema {:keys [context-fn on-plan] :as opts} request]
  (let [gql-req (parse-graphql-request request opts)
        ctx (if (fn? context-fn) (context-fn request) {})
        deadline-ns (deadline-from (request-timeout-ms opts request))]
    (if (contains? gql-req :batch)
      (compute-batch-plans schema opts request (:batch gql-req) ctx deadline-ns)
      (let [compiled-plan (plan-gql-request schema opts request gql-req ctx deadline-ns)
            enriched-req (assoc request
                                :grafir/plan compiled-plan
                                :grafir/cost-bound (:plan/cost-bound compiled-plan)
                                :grafir/ctx ctx
                                :grafir/request gql-req)]
        (when (fn? on-plan)
          (on-plan enriched-req compiled-plan))
        enriched-req))))


;; ---------------------------------------------------------------------------
;; Public Ring Middleware & Handler
;; ---------------------------------------------------------------------------

(defn wrap-plan
  "Ring middleware that parses the incoming GraphQL request, computes the
   deterministic Plan IR and static cost bound before execution, attaches
   :grafir/plan and :grafir/cost-bound to the request map, and invokes
   optional (:on-plan opts). With :allow-batch? true a JSON array body
   attaches :grafir/batch (a vector of {:request :plan} or {:request :error})
   and the summed :grafir/cost-bound instead. The planning deadline follows
   the same :timeout-ms-fn, :grafir/timeout-ms, and :timeout-ms precedence as
   ring-handler."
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


(defn- execute-batch
  "Executes planned batch entries in order under one shared deadline and
   returns the vector of GraphQL responses."
  [schema {:keys [on-event on-error wrap-mutation]} entries ctx adapter-ctx deadline-ns]
  (mapv (fn [{p :plan err :error}]
          (if err
            (let [[errors public?] (exec/format-request-errors err)]
              (when-not public?
                (exec/report-error! on-error err {:phase :http}))
              {:errors errors})
            (let [remaining (when deadline-ns
                              (long (Math/ceil (/ (double (- (long deadline-ns) (System/nanoTime)))
                                                  1000000.0))))]
              (if (and (some? remaining) (<= (long remaining) 0))
                {:errors [{:message "Execution timed out"
                           :extensions {:code "TIMEOUT"}}]}
                (exec/execute schema p
                              {:ctx ctx
                               :timeout-ms remaining
                               :on-event on-event
                               :on-error on-error
                               :wrap-mutation wrap-mutation
                               :adapter-ctx adapter-ctx})))))
        entries))


(defn ring-handler
  "Creates a Ring-compatible GraphQL-over-HTTP handler.

   Options:
   - :schema        compiled Grafir schema (required)
   - :trusted-store optional grafir.plan/trusted-store
   - :trusted-only? when true, reject ad-hoc queries not in :trusted-store
   - :max-cost      optional maximum allowed static cost bound (for a batch,
                    the sum over its operations)
   - :limits        optional DoS limits map
   - :timeout-ms    optional per-request timeout in milliseconds (shared by
                    every operation of a batch)
   - :timeout-ms-fn optional (fn [request] timeout-ms-or-nil) resolving the
                    timeout per request; a non-nil result takes precedence
                    over :grafir/timeout-ms on the Ring request, which takes
                    precedence over :timeout-ms (for example the remaining
                    Lambda-Runtime-Deadline-Ms of each AWS Lambda invocation)
   - :context-fn    optional (fn [request] ctx-map)
   - :adapter-ctx   optional static context merged for data-source adapters
   - :adapter-ctx-fn optional (fn [request ctx] adapter-ctx-map), merged over :adapter-ctx
   - :max-body-bytes maximum request body size (default 1 MiB, HTTP 413 beyond it)
   - :allow-batch?  accept a JSON array of GraphQL requests in a POST body and
                    answer with a JSON array of responses (default false)
   - :max-batch-size maximum operations per batch (default 10, HTTP 400 beyond it)
   - :on-event      optional telemetry callback (fn [event-map] ...)
   - :on-error      optional callback (fn [{:keys [throwable path step phase]}] ...)
                    for unexpected exceptions that are masked
   - :wrap-mutation optional (fn [ctx field-info thunk] ...) wrapping each root
                    mutation field (see grafir.exec/execute)
   - :on-plan       optional pre-execution hook (fn [request plan] ...), called
                    once per planned operation

   POST requests must use Content-Type application/json or application/graphql
   (HTTP 415 otherwise), which keeps simple cross-site form posts out."
  [{:keys [schema on-event on-error adapter-ctx adapter-ctx-fn wrap-mutation] :as opts}]
  (fn [request]
    (let [media-type (negotiate-media-type request)]
      (try
        (let [timeout-ms (request-timeout-ms opts request)
              opts (assoc opts :timeout-ms timeout-ms :timeout-ms-fn (constantly timeout-ms))
              enriched (if (or (contains? request :grafir/plan)
                               (contains? request :grafir/batch))
                         request
                         (compute-request-plan schema opts request))
              ctx (or (:grafir/ctx enriched)
                      (when (fn? (:context-fn opts))
                        ((:context-fn opts) enriched))
                      {})
              adapter-ctx (merge adapter-ctx
                                 (when (fn? adapter-ctx-fn)
                                   (adapter-ctx-fn enriched ctx)))]
          (if (contains? enriched :grafir/batch)
            (json-response 200 media-type
                           (execute-batch schema opts (:grafir/batch enriched) ctx adapter-ctx
                                          (or (:grafir/deadline-ns enriched)
                                              (deadline-from timeout-ms))))
            (let [exec-result (exec/execute schema (:grafir/plan enriched)
                                            {:ctx ctx
                                             :timeout-ms timeout-ms
                                             :on-event on-event
                                             :on-error on-error
                                             :wrap-mutation wrap-mutation
                                             :adapter-ctx adapter-ctx})]
              (json-response (result-status media-type exec-result) media-type exec-result))))
        (catch Exception t
          (error-response-from-throwable media-type on-error t))))))
