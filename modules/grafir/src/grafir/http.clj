(ns grafir.http
  "Ring-compatible GraphQL-over-HTTP handler and pre-execution planning middleware.

   Supports POST (application/json and application/graphql, rejecting any other
   Content-Type with HTTP 415 and bodies over :max-body-bytes with HTTP 413) and
   GET (rejecting Mutations with HTTP 405), content negotiation for
   application/graphql-response+json and application/json, Trusted Documents,
   static cost limits, and exposing the computed Plan IR + cost bound to Ring
   middleware before execution. Options select the Apollo Server request
   dialect, CSRF prevention, automatic persisted queries with registration,
   the HTTP status policy, and the response encoding (see ring-handler)."
  (:require
    [grafir.budget :as budget]
    [grafir.deadline :as deadline]
    [grafir.error :as error]
    [grafir.exec :as exec]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.http.documents :as documents]
    [grafir.http.request :as request]
    [grafir.http.wire :as wire]
    [grafir.plan :as plan]))


(set! *warn-on-reflection* true)


;; ---------------------------------------------------------------------------
;; Public Defaults and Header Helpers
;; ---------------------------------------------------------------------------

(def default-media-types
  "Response media types in server preference order."
  wire/default-media-types)


(def default-max-body-bytes
  "Default maximum GraphQL request body size in bytes (1 MiB)."
  request/default-max-body-bytes)


(def default-max-batch-size
  "Default maximum number of operations in one batched HTTP request."
  request/default-max-batch-size)


(def default-csrf-request-headers
  "Headers whose non-empty presence makes a request preflighted for
   :csrf-prevention (the Apollo Server defaults)."
  request/default-csrf-request-headers)


(def default-apq-max-entries
  "Default number of documents an :apq cache keeps."
  documents/default-apq-max-entries)


(def default-apq-max-entry-bytes
  "Default maximum UTF-8 size in bytes of one document an :apq cache keeps."
  documents/default-apq-max-entry-bytes)


(defn parse-accept
  "Parses an Accept header into media ranges [{:type :subtype :q}] (lower
   case, q defaulting to 1.0). Malformed ranges are skipped."
  [accept]
  (wire/parse-accept accept))


(defn negotiate-media-type
  "Determines the response media type by GraphQL-over-HTTP content
   negotiation over the Accept header: each type of media-types (default
   default-media-types, in server preference order) takes the q value of its
   most specific matching media range, and the highest q wins (ties go to the
   more specific match, then to the type listed first). A missing Accept
   header yields the first type. With media-types given explicitly, an
   Accept header excluding every type (q=0 or no match) yields nil; the
   one-argument arity answers :graphql-response+json instead."
  ([request]
   (wire/negotiate-media-type request))
  ([request media-types]
   (wire/negotiate-media-type request media-types)))


(defn apq-cache-atom
  "Creates the in-memory store of an :apq option."
  []
  (documents/apq-cache-atom))


;; ---------------------------------------------------------------------------
;; Planning
;; ---------------------------------------------------------------------------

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


(defn- prevalidated-document
  "Parses and validates an ad-hoc query string, as grafir.plan/explain does,
   and returns the prevalidated entry explain accepts."
  [schema limits deadline-ns query]
  (let [doc (parser/parse-document query limits)
        errs (validate/validate-document schema doc (cond-> (or limits {})
                                                      deadline-ns (assoc :deadline-ns deadline-ns)))]
    (when (seq errs)
      (throw (error/validation-error errs)))
    {:trusted/id :prevalidated :ast doc}))


(defn- document-operation
  "The operation of a parsed document or trusted entry selected by
   operation-name, or nil when it does not resolve."
  [doc-input operation-name]
  (let [ops (or (:trusted/operations doc-input)
                (filterv #(= :operation-definition (:kind %)) (:definitions (:ast doc-input))))]
    (if (some? operation-name)
      (first (filter #(= operation-name (:name %)) ops))
      (when (= 1 (count ops)) (first ops)))))


(defn- get-mutation-error
  [{:keys [request-dialect]}]
  (if (= :apollo request-dialect)
    (error/public-error :method-not-allowed "GET requests only support query operations, not mutation operations"
                        {:code "BAD_REQUEST"
                         :data {:grafir/http-status 405
                                :grafir/http-headers {"allow" "POST"}}})
    (error/public-error :method-not-allowed "Mutations are not allowed over HTTP GET"
                        {:code "METHOD_NOT_ALLOWED"
                         :data {:grafir/http-status 405
                                :grafir/http-headers {"allow" "POST"}}})))


(defn- plan-gql-request
  "Plans one GraphQL request: resolves its document, parses and validates it,
   registers an APQ document, rejects a Mutation over GET (before variable
   coercion), and plans the selected operation."
  [schema {:keys [max-cost limits apq] :as opts} request gql-req ctx deadline-ns]
  (let [{:keys [document register]} (documents/resolve-document-input opts gql-req)
        doc-input (if (string? document)
                    (prevalidated-document schema limits deadline-ns document)
                    document)
        _ (when register
            (documents/apq-register! apq register (:query gql-req)))
        operation (document-operation doc-input (:operation-name gql-req))
        _ (when (and (= :get (:request-method request))
                     (= :mutation (:operation operation)))
            (throw (get-mutation-error opts)))
        compiled-plan (plan/explain schema doc-input
                                    {:variables (:variables gql-req)
                                     :operation-name (:operation-name gql-req)
                                     :ctx ctx
                                     :limits limits
                                     :max-cost max-cost
                                     :deadline-ns deadline-ns})]
    (when (and (= :get (:request-method request))
               (= :mutation (get-in compiled-plan [:plan/operation :type])))
      (throw (get-mutation-error opts)))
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
                          (catch Throwable t
                            (error/rethrow-if-fatal! t)
                            {:request gql-req :error t})))
                      gql-reqs)
        total (reduce + 0 (keep #(get-in % [:plan :plan/cost-bound]) entries))]
    (when (and (some? max-cost) (> (long total) (long max-cost)))
      (throw (error/public-error :cost-limit (str "Batched query cost " total " exceeds maximum allowed cost of " max-cost)
                                 {:code "COST_LIMIT_EXCEEDED"
                                  :extensions {:costBound total
                                               :maxCost max-cost}
                                  :data {:grafir/http-status 400}})))
    (when (some? (:budget opts))
      (budget/enforce! (keep :plan entries) (:budget opts)))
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


(defn- http-stage-error
  "Marks an exception raised while handling the HTTP request itself (CSRF,
   request parsing, negotiation, context construction), as opposed to the
   GraphQL request."
  [^Throwable t]
  (ex-info (or (.getMessage t) "HTTP request error") {::http-stage t} t))


(defn- parse-http-request
  "Runs the HTTP stage: CSRF prevention, request parsing, Accept
   negotiation, and context construction."
  [{:keys [context-fn csrf-prevention reject-unacceptable? media-types] :as opts} request]
  (try
    (request/check-csrf! request csrf-prevention)
    (let [gql-req (request/parse-graphql-request request opts)]
      (when (and reject-unacceptable?
                 (nil? (wire/negotiate-media-type request (or media-types wire/default-media-types))))
        (throw (request/not-acceptable (or media-types wire/default-media-types))))
      {:gql-req gql-req
       :ctx (if (fn? context-fn) (context-fn request) {})})
    (catch Throwable t
      (error/rethrow-if-fatal! t)
      (throw (http-stage-error t)))))


(defn- graphql-stage-error
  "Marks an exception raised during the GraphQL stage (document lookup,
   parsing, validation, planning, cost/budget enforcement, or :on-plan)."
  [ctx ^Throwable t]
  (ex-info (or (.getMessage t) "GraphQL request error")
           {::graphql-stage t ::ctx ctx}
           t))


(defn- compute-request-plan
  [schema {:keys [on-plan] :as opts} request]
  (let [{:keys [gql-req ctx]} (parse-http-request opts request)]
    (try
      (let [deadline-ns (deadline/from-timeout (deadline/now-ns) (request-timeout-ms opts request))]
        (if (contains? gql-req :batch)
          (compute-batch-plans schema opts request (:batch gql-req) ctx deadline-ns)
          (let [compiled-plan (plan-gql-request schema opts request gql-req ctx deadline-ns)
                _ (when (some? (:budget opts))
                    (budget/enforce! [compiled-plan] (:budget opts)))
                enriched-req (assoc request
                                    :grafir/plan compiled-plan
                                    :grafir/cost-bound (:plan/cost-bound compiled-plan)
                                    :grafir/ctx ctx
                                    :grafir/request gql-req
                                    :grafir/deadline-ns deadline-ns)]
            (when (fn? on-plan)
              (on-plan enriched-req compiled-plan))
            enriched-req)))
      (catch Throwable t
        (error/rethrow-if-fatal! t)
        (throw (graphql-stage-error ctx t))))))


;; ---------------------------------------------------------------------------
;; Responses
;; ---------------------------------------------------------------------------

(defn- request-error-http-status
  "HTTP status of a public GraphQL request error answered without data."
  [{:keys [request-error-status]} media-type]
  (cond
    (some? request-error-status) request-error-status
    (= :json media-type) 200
    :else 400))


(defn- http-extension-head
  "The status and headers of the first error carrying extensions.http."
  [errors]
  (let [http (some #(get-in % [:extensions :http]) errors)]
    [(:status http) (:headers http)]))


(defn- result-response
  "Builds the response of an execution result."
  [{:keys [error-http-extensions? result-headers] :as opts} media-type result]
  (let [[ext-status ext-headers] (when error-http-extensions? (http-extension-head (:errors result)))
        status (cond
                 (some? ext-status) ext-status
                 (contains? result :data) 200
                 (some #(= "INTERNAL_SERVER_ERROR" (get-in % [:extensions :code])) (:errors result)) 500
                 :else (request-error-http-status opts media-type))]
    (wire/json-response opts status media-type (wire/response-body opts result)
                        (merge result-headers ext-headers))))


(defn- error-response-from-throwable
  "Builds the HTTP error response for a request-level exception. Unexpected
   exceptions are masked, reported to on-error, and answered with HTTP 500.
   graphql-stage? adds :result-headers."
  [{:keys [on-error result-headers error-response-fn] :as opts} request media-type graphql-stage? ^Throwable t]
  (let [data (ex-data t)
        explicit-status (:grafir/http-status data)
        [errors public?] (error/format-request-errors t)
        status (cond
                 (some? explicit-status) explicit-status
                 (not public?) 500
                 :else (request-error-http-status opts media-type))
        response (wire/json-response opts status media-type (wire/response-body opts {:errors errors})
                                     (merge (when graphql-stage? result-headers)
                                            (:grafir/http-headers data)))]
    (when-not public?
      (error/report-error! on-error t {:phase :http}))
    (if (and (not graphql-stage?) (fn? error-response-fn))
      (error-response-fn request (or (:grafir/error-kind data) :internal) response)
      response)))


(defn- stage-error-response
  "Answers an exception thrown by compute-request-plan."
  [opts request media-type ^Throwable t]
  (let [data (ex-data t)]
    (cond
      (contains? data ::http-stage)
      (error-response-from-throwable opts request media-type false (::http-stage data))

      (contains? data ::graphql-stage)
      (error-response-from-throwable opts request media-type true (::graphql-stage data))

      :else
      (error-response-from-throwable opts request media-type false t))))


(defn- response-media-type
  [{:keys [media-types]} request]
  (let [media-types (or media-types wire/default-media-types)]
    (or (wire/negotiate-media-type request media-types) (first media-types))))


;; ---------------------------------------------------------------------------
;; Public Ring Middleware & Handler
;; ---------------------------------------------------------------------------

(defn wrap-plan
  "Ring middleware that parses the incoming GraphQL request, computes the
   deterministic Plan IR and static cost bound before execution, attaches
   :grafir/plan and :grafir/cost-bound to the request map, and invokes
   optional (:on-plan opts). With :allow-batch? true a JSON array body
   attaches :grafir/batch (a vector of {:request :plan} or {:request :error})
   and the summed :grafir/cost-bound instead. It accepts the request,
   CSRF, negotiation, APQ, and response options of ring-handler. The
   planning deadline follows the same :timeout-ms-fn, :grafir/timeout-ms,
   and :timeout-ms precedence as ring-handler."
  ([schema]
   (wrap-plan schema {}))
  ([schema opts]
   (documents/validate-apq! (:apq opts))
   (fn [handler]
     (fn [request]
       (let [media-type (response-media-type opts request)]
         (try
           (let [enriched (compute-request-plan schema opts request)]
             (handler enriched))
           (catch Throwable t
             (error/rethrow-if-fatal! t)
             (stage-error-response opts request media-type t))))))))


(defn- timeout-result
  "The result of a request whose deadline passed before execution."
  []
  {:errors (first (error/format-request-errors (error/timeout-error)))})


(defn- execute-batch
  "Executes planned batch entries in order under one shared deadline and
   returns the vector of GraphQL responses."
  [schema {:keys [on-event on-error wrap-mutation error-locations?] :as opts} entries ctx adapter-ctx deadline-ns]
  (mapv (fn [{p :plan err :error}]
          (if err
            (let [[errors public?] (error/format-request-errors err)]
              (when-not public?
                (error/report-error! on-error err {:phase :http}))
              (wire/response-body opts {:errors errors}))
            (let [remaining (deadline/remaining-ms deadline-ns)]
              (wire/response-body
                opts
                (if (and (some? remaining) (<= (long remaining) 0))
                  (timeout-result)
                  (exec/execute schema p
                                {:ctx ctx
                                 :timeout-ms remaining
                                 :on-event on-event
                                 :on-error on-error
                                 :wrap-mutation wrap-mutation
                                 :adapter-ctx adapter-ctx
                                 :error-locations? error-locations?}))))))
        entries))


(defn ring-handler
  "Creates a Ring-compatible GraphQL-over-HTTP handler.

   Options:
   - :schema        compiled Grafir schema (required)
   - :trusted-store optional grafir.plan/trusted-store
   - :trusted-only? when true, reject ad-hoc queries not in :trusted-store
   - :budget        limit :step-calls and :response-nodes across the batch,
                    and :depth per operation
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
   - :max-body-bytes maximum request body size (default 1 MiB, HTTP 413 beyond
                    it, or beyond a larger declared Content-Length). It
                    applies to bodies this handler reads: a POST :body that
                    upstream middleware already decoded into a map or vector
                    is accepted in both dialects, and limiting its size is
                    that middleware's responsibility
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

   Request handling:
   - :request-dialect :grafir (default) or :apollo. :apollo validates requests
                    as Apollo Server 4/5 does: a POST body is JSON when its
                    Content-Type is application/json or */*+json (an empty
                    body is {}), and must be a non-empty JSON object with a
                    string query and object variables / extensions and a
                    string operationName; a JSON array answers \"Operation
                    batching disabled.\" unless :allow-batch?; a GET request
                    may carry only an application/json Content-Type (HTTP
                    415) and each search parameter at most once; a request
                    without a query or persisted query is rejected. These
                    errors answer HTTP 400 with code BAD_REQUEST and Apollo's
                    messages, and a Mutation over GET answers HTTP 405
                    BAD_REQUEST with Allow: POST.
   - :csrf-prevention true or {:request-headers [header ...]}: rejects (HTTP
                    400, BAD_REQUEST) any request without a Content-Type, or
                    whose Content-Type is application/x-www-form-urlencoded,
                    multipart/form-data, or text/plain, unless it carries a
                    non-empty value for one of the request headers (default
                    default-csrf-request-headers). Such a request is one a
                    browser sends cross-site without a CORS preflight.
   - :apq           {:cache (apq-cache-atom) :max-entries n :max-entry-bytes b}
                    enables Apollo automatic persisted query registration: a
                    query sent with extensions.persistedQuery {version 1,
                    sha256Hash} must hash to sha256Hash and is registered
                    once it validates (the oldest of more than :max-entries,
                    default 1000, are evicted, and a query above
                    :max-entry-bytes, default 65536, runs without being
                    stored); a hash alone runs the registered document or
                    answers PERSISTED_QUERY_NOT_FOUND with HTTP 200 and
                    Cache-Control: private, no-cache, must-revalidate. Another
                    version or a mismatched hash answers HTTP 400.

   Responses:
   - :media-types   supported response media types in server preference
                    order (default [:graphql-response+json :json]); the
                    first answers a request without Accept
   - :reject-unacceptable? when true, a request whose Accept header accepts
                    none of :media-types answers HTTP 406 (BAD_REQUEST) after
                    request validation and before planning; otherwise it gets
                    the first of :media-types
   - :request-error-status HTTP status of a GraphQL request answered without
                    data (parse, validation, operation selection, and variable
                    coercion errors). Default: 200 for application/json and
                    400 for application/graphql-response+json.
   - :error-http-extensions? when true, the first error carrying
                    extensions.http {:status n :headers {...}} sets the
                    response status and headers (also with data), and
                    extensions.http is removed from every error
   - :error-locations? when true, execution errors with a path and no
                    locations get the locations of the applicable field selections
   - :default-error-code extensions.code given to errors without one
   - :format-error  optional (fn [error-map] error-map) applied to every
                    error before encoding
   - :result-headers headers added to responses of GraphQL requests (results
                    and errors after the request was accepted), not to
                    responses of rejected HTTP requests
   - :write-json    (fn [value] json-string) encoder (default
                    clojure.data.json/write-str); :read-json (fn [string]
                    value) decoder for bodies and parameters (default
                    clojure.data.json/read-str)
   - :trailing-newline? append a newline to every JSON body
   - :error-response-fn optional (fn [request error-kind response] response)
                    replacing the response of a rejected HTTP request
                    (error-kind :csrf, :bad-request, :malformed-json,
                    :unsupported-media-type, :method-not-allowed,
                    :payload-too-large, :not-acceptable, or :internal for a
                    failing :context-fn)

   Response bodies list errors before data, and every error lists message,
   locations, path, and extensions in that order.

   POST requests must use Content-Type application/json or application/graphql
   (HTTP 415 otherwise), which keeps simple cross-site form posts out."
  [{:keys [schema on-event on-error adapter-ctx adapter-ctx-fn wrap-mutation] :as opts}]
  (documents/validate-apq! (:apq opts))
  (fn [request]
    (let [media-type (response-media-type opts request)]
      (try
        (let [timeout-ms (request-timeout-ms opts request)
              opts (assoc opts :timeout-ms timeout-ms :timeout-ms-fn (constantly timeout-ms))
              enriched (if (or (contains? request :grafir/plan)
                               (contains? request :grafir/batch))
                         request
                         (compute-request-plan schema opts request))
              _ (when (and (some? (:budget opts)) (identical? enriched request))
                  (try
                    (budget/enforce! (if-let [batch (:grafir/batch enriched)]
                                       (keep :plan batch)
                                       [(:grafir/plan enriched)])
                                     (:budget opts))
                    (catch Throwable t
                      (error/rethrow-if-fatal! t)
                      (throw (graphql-stage-error (:grafir/ctx enriched) t)))))
              ctx (or (:grafir/ctx enriched)
                      (when (fn? (:context-fn opts))
                        ((:context-fn opts) enriched))
                      {})
              adapter-ctx (merge adapter-ctx
                                 (when (fn? adapter-ctx-fn)
                                   (adapter-ctx-fn enriched ctx)))
              deadline-ns (or (:grafir/deadline-ns enriched)
                              (deadline/from-timeout (deadline/now-ns) timeout-ms))]
          (if (contains? enriched :grafir/batch)
            (wire/json-response opts 200 media-type
                                (execute-batch schema opts (:grafir/batch enriched) ctx adapter-ctx deadline-ns)
                                (:result-headers opts))
            (let [compiled-plan (:grafir/plan enriched)
                  remaining (deadline/remaining-ms deadline-ns)
                  exec-result (if (and (some? remaining) (<= (long remaining) 0))
                                (timeout-result)
                                (exec/execute schema compiled-plan
                                              {:ctx ctx
                                               :timeout-ms remaining
                                               :on-event on-event
                                               :on-error on-error
                                               :wrap-mutation wrap-mutation
                                               :adapter-ctx adapter-ctx
                                               :error-locations? (:error-locations? opts)}))]
              (result-response opts media-type exec-result))))
        (catch Throwable t
          (error/rethrow-if-fatal! t)
          (stage-error-response opts request media-type t))))))
