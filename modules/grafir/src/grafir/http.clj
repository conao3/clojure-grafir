(ns grafir.http
  "Ring-compatible GraphQL-over-HTTP handler and pre-execution planning middleware.

   Supports POST (application/json and application/graphql) and GET (rejecting
   Mutations with HTTP 405), content negotiation for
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
                      dk (URLDecoder/decode k (.name StandardCharsets/UTF_8))
                      dv (if (some? v)
                           (URLDecoder/decode v (.name StandardCharsets/UTF_8))
                           "")]
                  (assoc acc dk dv))))
            {}
            (str/split qs #"&"))))


(defn- request-query-params
  [request]
  (merge (decode-query-string (:query-string request))
         (into {} (map (fn [[k v]] [(name k) v])) (:query-params request))))


(defn- read-body-string
  [body]
  (cond
    (nil? body) ""
    (string? body) body
    (instance? InputStream body) (slurp body :encoding "UTF-8")
    (instance? Reader body) (slurp body)
    :else (str body)))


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
  [request]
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
      (let [ct (some-> (get-header request "content-type") str/lower-case)
            body (:body request)]
        (cond
          (and ct (str/starts-with? ct "application/graphql"))
          (let [raw-vars (get qparams "variables")
                vars (when-not (str/blank? raw-vars)
                       (parse-json-strict raw-vars "variables query parameter"))]
            {:query (read-body-string body)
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
          (let [body-str (read-body-string body)]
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
  [media-type ^Throwable t]
  (let [data (when (instance? clojure.lang.ExceptionInfo t) (ex-data t))
        ekind (:grafir/error-kind data)
        explicit-status (:grafir/http-status data)
        errors (cond
                 (= :validation ekind)
                 (vec (:errors data))

                 (or (contains? #{:syntax :limit :coercion :cost-limit :operation-selection
                                  :untrusted-document :malformed-json :method-not-allowed}
                                ekind)
                     (contains? #{:masked-column-in-filter :masked-column-in-sort :masked-column-in-cursor}
                                (:grafir/error data))
                     (true? (:grafir/public? data)))
                 [(cond-> {:message (or (.getMessage t) "Request error")}
                    (seq (:locations data)) (assoc :locations (:locations data))
                    (some? (:extensions data)) (assoc :extensions (:extensions data)))]

                 :else
                 [{:message "Internal server error"}])
        status (cond
                 (some? explicit-status) explicit-status
                 (= :json media-type) 200
                 :else 400)]
    (json-response status media-type {:errors errors})))


(defn- compute-request-plan
  [schema {:keys [trusted-store trusted-only? max-cost limits timeout-ms context-fn on-plan]} request]
  (let [gql-req (parse-graphql-request request)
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
           (catch Throwable t
             (error-response-from-throwable media-type t))))))))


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
   - :on-event      optional telemetry callback (fn [event-map] ...)
   - :on-plan       optional pre-execution hook (fn [request plan] ...)"
  [{:keys [schema timeout-ms on-event adapter-ctx] :as opts}]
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
              exec-result (exec/execute schema compiled-plan
                                        {:ctx ctx
                                         :timeout-ms timeout-ms
                                         :on-event on-event
                                         :adapter-ctx adapter-ctx})]
          (json-response 200 media-type exec-result))
        (catch Throwable t
          (error-response-from-throwable media-type t))))))
