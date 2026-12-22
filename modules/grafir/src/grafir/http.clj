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
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.budget :as budget]
    [grafir.exec :as exec]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.plan :as plan])
  (:import
    (java.io
      ByteArrayOutputStream
      InputStream
      Reader)
    (java.nio
      ByteBuffer)
    (java.nio.charset
      CharacterCodingException
      CodingErrorAction
      StandardCharsets)))


(set! *warn-on-reflection* true)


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


(def ^:private media-type-parts
  {:graphql-response+json ["application" "graphql-response+json"]
   :json ["application" "json"]})


(def default-media-types
  "Supported response media types in the default server preference order."
  [:graphql-response+json :json])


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
   (or (negotiate-media-type request default-media-types) :graphql-response+json))
  ([request media-types]
   (let [accept (get-header request "accept")]
     (if (str/blank? accept)
       (first media-types)
       (let [ranges (parse-accept accept)
             candidates (keep (fn [[idx k]]
                                (let [[t st] (media-type-parts k)]
                                  (when-let [[spec q] (range-match ranges t st)]
                                    (when (pos? (double q))
                                      {:media k :q q :spec spec :pref (- (long idx))}))))
                              (map-indexed vector media-types))]
         (when (seq candidates)
           (:media (last (sort-by (juxt :q :spec :pref) candidates)))))))))


(defn- content-type-header
  [media-type]
  (case media-type
    :json "application/json; charset=utf-8"
    "application/graphql-response+json; charset=utf-8"))


;; ---------------------------------------------------------------------------
;; Response Encoding
;; ---------------------------------------------------------------------------

(defn- order-error
  "Orders the keys of a GraphQL error as message, locations, path,
   extensions, then any other key."
  [err]
  (let [known [:message :locations :path :extensions]
        ordered (reduce (fn [m k]
                          (if (contains? err k) (assoc m k (get err k)) m))
                        (array-map)
                        known)]
    (reduce-kv (fn [m k v] (if (contains? m k) m (assoc m k v)))
               ordered
               (apply dissoc err known))))


(defn- order-location
  [loc]
  (if (and (map? loc) (contains? loc :line))
    (array-map :line (:line loc) :column (:column loc))
    loc))


(defn- finish-error
  "Applies the response-level error options to one error map."
  [{:keys [default-error-code error-http-extensions? format-error]} err]
  (let [err (cond-> err
              (seq (:locations err)) (update :locations #(mapv order-location %))
              (and default-error-code (nil? (get-in err [:extensions :code])))
              (update :extensions #(assoc (or % (array-map)) :code default-error-code))
              (and error-http-extensions? (contains? (:extensions err) :http))
              (update :extensions dissoc :http))
        err (if (fn? format-error) (format-error err) err)]
    (order-error err)))


(defn- response-body
  "Orders a GraphQL response map as errors, then data, then extensions."
  [opts {:keys [errors] :as result}]
  (cond-> (array-map)
    (seq errors) (assoc :errors (mapv #(finish-error opts %) errors))
    (contains? result :data) (assoc :data (:data result))
    (contains? result :extensions) (assoc :extensions (:extensions result))))


(defn- encode-body
  [{:keys [write-json trailing-newline?]} value]
  (let [s (if (fn? write-json) (write-json value) (json/write-str value))]
    (if trailing-newline? (str s "\n") s)))


(defn- json-response
  ([opts status media-type value]
   (json-response opts status media-type value nil))
  ([opts status media-type value headers]
   {:status status
    :headers (merge {"content-type" (content-type-header media-type)} headers)
    :body (encode-body opts value)}))


;; ---------------------------------------------------------------------------
;; Request Parsing Helpers
;; ---------------------------------------------------------------------------

(defn- percent-decode
  "Decodes the percent escapes of s as UTF-8, or returns nil when an escape is
   malformed or the bytes are not valid UTF-8."
  [^String s]
  (let [n (.length s)
        out (StringBuilder.)
        decoder (-> StandardCharsets/UTF_8
                    (.newDecoder)
                    (.onMalformedInput CodingErrorAction/REPORT)
                    (.onUnmappableCharacter CodingErrorAction/REPORT))]
    (loop [i 0]
      (if (>= i n)
        (.toString out)
        (let [c (.charAt s i)]
          (if-not (= c \%)
            (do (.append out c) (recur (inc i)))
            (let [bytes (ByteArrayOutputStream.)
                  end (loop [j i]
                        (if (and (< j n) (= \% (.charAt s j)))
                          (let [hex (when (<= (+ j 3) n) (subs s (inc j) (+ j 3)))]
                            (if (and hex (re-matches #"[0-9A-Fa-f]{2}" hex))
                              (do (.write bytes (Integer/parseInt hex 16)) (recur (+ j 3)))
                              -1))
                          j))]
              (when-not (neg? (long end))
                (when-let [decoded (try
                                     (str (.decode decoder (ByteBuffer/wrap (.toByteArray bytes))))
                                     (catch CharacterCodingException _ nil))]
                  (.append out decoded)
                  (recur (long end)))))))))))


(defn- decode-component
  "Decodes one application/x-www-form-urlencoded component (+ is a space); a
   malformed percent escape or invalid UTF-8 leaves the escapes undecoded."
  [^String s]
  (let [s (str/replace s "+" " ")]
    (or (percent-decode s) s)))


(defn- query-pairs
  "The [name value] pairs of a query string in order."
  [qs]
  (if (str/blank? qs)
    []
    (into []
          (keep (fn [pair]
                  (when-not (str/blank? pair)
                    (let [[k v] (str/split pair #"=" 2)]
                      [(decode-component k) (decode-component (or v ""))]))))
          (str/split qs #"&"))))


(defn- duplicate-query-param
  [param-name]
  (ex-info (str "Query parameter '" param-name "' must not be specified multiple times")
           {:grafir/error-kind :malformed-json
            :grafir/http-status 400
            :grafir/public? true
            :extensions {:code "BAD_USER_INPUT"}}))


(defn- request-query-params
  [request]
  (let [from-qs (reduce (fn [acc [k v]]
                          (when (contains? acc k)
                            (throw (duplicate-query-param k)))
                          (assoc acc k v))
                        {}
                        (query-pairs (:query-string request)))
        from-qp (reduce-kv (fn [acc k v]
                             (let [k-str (name k)]
                               (when (and (some? v) (not (string? v)))
                                 (throw (duplicate-query-param k-str)))
                               (assoc acc k-str v)))
                           {}
                           (:query-params request))]
    (merge from-qs from-qp)))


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
  (let [limit (long max-bytes)]
    (when (or (> (.length s) limit)
              (> (alength (.getBytes s StandardCharsets/UTF_8)) limit))
      (throw (payload-too-large max-bytes))))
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
  "Reads the request body as a UTF-8 string. A Content-Length header above
   max-bytes is rejected before reading."
  [request max-bytes]
  (let [body (:body request)
        declared (some-> (get-header request "content-length") str/trim parse-long)]
    (when (and declared (> (long declared) (long max-bytes)))
      (throw (payload-too-large max-bytes)))
    (cond
      (nil? body) ""
      (string? body) (check-string-size! body max-bytes)
      (bytes? body) (let [bs ^bytes body]
                      (when (> (alength bs) (long max-bytes))
                        (throw (payload-too-large max-bytes)))
                      (String. bs StandardCharsets/UTF_8))
      (instance? InputStream body) (read-input-stream-limited body max-bytes)
      (instance? Reader body) (read-reader-limited body max-bytes)
      :else (check-string-size! (str body) max-bytes))))


(defn- media-type
  "Returns the lower-cased media type of a Content-Type header without parameters."
  [content-type]
  (when (string? content-type)
    (let [mt (str/trim (first (str/split content-type #";" 2)))]
      (when-not (str/blank? mt)
        (str/lower-case mt)))))


(defn- read-json-str
  [{:keys [read-json]} s]
  (if (fn? read-json) (read-json s) (json/read-str s)))


(defn- parse-json-strict
  [opts s context-label]
  (try
    (read-json-str opts s)
    (catch StackOverflowError _
      (throw (ex-info (str "Malformed JSON in " context-label)
                      {:grafir/error-kind :malformed-json
                       :grafir/http-status 400
                       :grafir/public? true
                       :extensions {:code "BAD_USER_INPUT"}})))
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


(defn- string-keys
  [m]
  (into {} (map (fn [[k v]] [(name k) v])) m))


(defn- json-request->gql
  "Builds a GraphQL request map from a decoded JSON request object (string or
   keyword keys). documentId and the Apollo APQ extension
   (extensions.persistedQuery) are kept apart."
  [m qparams]
  (let [m (string-keys m)
        ext (get m "extensions")
        ext (if (map? ext) (string-keys ext) {})
        pq (get ext "persistedQuery")
        pq (when (map? pq) (string-keys pq))
        vars (get m "variables")]
    (when (and (some? vars) (not (map? vars)))
      (throw (bad-request "GraphQL variables must be a JSON object")))
    {:query (get m "query")
     :variables vars
     :operation-name (or (get m "operationName") (get qparams "operationName"))
     :document-id (get m "documentId")
     :persisted-query pq
     :persisted-hash (get pq "sha256Hash")}))


(defn- check-batch!
  [batch max-batch-size]
  (when (empty? batch)
    (throw (bad-request "Batched GraphQL request must contain at least one operation" "BAD_USER_INPUT")))
  (when (> (count batch) (long max-batch-size))
    (throw (bad-request (str "Batched GraphQL request exceeds the maximum of " max-batch-size " operations")
                        "BATCH_LIMIT_EXCEEDED")))
  batch)


(def default-max-batch-size
  "Default maximum number of operations in one batched HTTP request."
  10)


(defn- method-not-allowed
  [method]
  (ex-info (str "HTTP method " (str/upper-case (name (or method :unknown))) " not allowed")
           {:grafir/error-kind :method-not-allowed
            :grafir/http-status 405
            :grafir/http-headers {"allow" "GET, POST"}
            :grafir/public? true}))


(defn- parse-grafir-request
  "Extracts {:query :variables :operation-name :document-id :persisted-hash}
   from a Ring request, or {:batch [request ...]} for a JSON array body when
   batching is enabled."
  [request {:keys [max-body-bytes allow-batch? max-batch-size] :as opts}]
  (let [method (:request-method request)
        qparams (request-query-params request)
        max-body-bytes (or max-body-bytes default-max-body-bytes)
        max-batch-size (or max-batch-size default-max-batch-size)
        batch (fn [items]
                (check-batch! items max-batch-size)
                (doseq [item items]
                  (when-not (map? item)
                    (throw (bad-request "Each batched GraphQL request must be a JSON object"))))
                {:batch (mapv #(json-request->gql % qparams) items)})]
    (case method
      :get
      (let [raw-vars (get qparams "variables")
            vars (when-not (str/blank? raw-vars)
                   (let [parsed (parse-json-strict opts raw-vars "variables query parameter")]
                     (when-not (map? parsed)
                       (throw (bad-request "GraphQL variables must be a JSON object")))
                     parsed))
            raw-ext (get qparams "extensions")
            ext (when-not (str/blank? raw-ext)
                  (let [parsed (parse-json-strict opts raw-ext "extensions query parameter")]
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
                       (let [parsed (parse-json-strict opts raw-vars "variables query parameter")]
                         (when-not (map? parsed)
                           (throw (bad-request "GraphQL variables must be a JSON object")))
                         parsed))]
            {:query (read-body-string request max-body-bytes)
             :variables vars
             :operation-name (get qparams "operationName")
             :document-id (get qparams "documentId")})

          (map? body)
          (json-request->gql body qparams)

          (and allow-batch? (sequential? body))
          (batch (vec body))

          :else
          (let [body-str (read-body-string request max-body-bytes)]
            (when (str/blank? body-str)
              (throw (bad-request "Empty GraphQL request body")))
            (let [parsed (parse-json-strict opts body-str "request body")]
              (cond
                (map? parsed)
                (json-request->gql parsed qparams)

                (and allow-batch? (sequential? parsed))
                (batch (vec parsed))

                :else
                (throw (bad-request (if allow-batch?
                                      "GraphQL request body must be a JSON object or array"
                                      "GraphQL request body must be a JSON object"))))))))

      (throw (method-not-allowed method)))))


;; ---------------------------------------------------------------------------
;; Apollo Server Request Dialect
;; ---------------------------------------------------------------------------

(defn- apollo-bad-request
  ([message]
   (apollo-bad-request message 400))
  ([message status]
   (ex-info message {:grafir/error-kind :bad-request
                     :grafir/http-status status
                     :grafir/public? true
                     :extensions {:code "BAD_REQUEST"}})))


(defn- json-media-type?
  "Whether a Content-Type names application/json or a +json structured syntax."
  [content-type]
  (let [mt (or (media-type content-type) "")]
    (or (= "application/json" mt) (str/ends-with? mt "+json"))))


(def ^:private mime-token-re #"[!#$%&'*+.^_`|~0-9A-Za-z-]+")


(defn- mime-essence
  "The essence (type/subtype, lower case) of a Content-Type header parsed as
   in the WHATWG MIME Sniffing standard, or nil when it does not parse."
  [content-type]
  (let [[essence] (str/split (str/replace content-type #"^[\t\n\r ]+" "") #";" 2)
        [t st] (str/split (str/replace essence #"[\t\n\r ]+$" "") #"/" 2)]
    (when (and t st (re-matches mime-token-re t) (re-matches mime-token-re st))
      (str/lower-case (str t "/" st)))))


(defn- apollo-request-object
  "Validates one decoded POST request object as Apollo Server does."
  [body]
  (when-not (and (map? body) (seq body))
    (throw (apollo-bad-request "POST body missing, invalid Content-Type, or JSON object has no keys.")))
  (let [body (string-keys body)
        query (get body "query")
        variables (get body "variables")
        extensions (get body "extensions")
        operation-name (get body "operationName")]
    (when-not (or (nil? query) (false? query) (= "" query) (string? query))
      (throw (apollo-bad-request "GraphQL queries must be strings.")))
    (when (string? variables)
      (throw (apollo-bad-request (str "`variables` in a POST body should be provided as an object, "
                                      "not a recursively JSON-encoded string."))))
    (when (string? extensions)
      (throw (apollo-bad-request (str "`extensions` in a POST body should be provided as an object, "
                                      "not a recursively JSON-encoded string."))))
    (when (and (some? extensions) (not (map? extensions)))
      (throw (apollo-bad-request "`extensions` in a POST body must be an object if provided.")))
    (when (and (some? variables) (not (map? variables)))
      (throw (apollo-bad-request "`variables` in a POST body must be an object if provided.")))
    (when (and (some? operation-name) (not (string? operation-name)))
      (throw (apollo-bad-request "`operationName` in a POST body must be a string if provided.")))
    (let [pq (when (map? extensions) (get (string-keys extensions) "persistedQuery"))
          pq (when (map? pq) (string-keys pq))]
      {:query (when (string? query) query)
       :variables variables
       :operation-name operation-name
       :persisted-query pq
       :persisted-hash (get pq "sha256Hash")})))


(defn- search-param-once
  [pairs param-name]
  (let [values (keep (fn [[k v]] (when (= k param-name) v)) pairs)]
    (case (count values)
      0 nil
      1 (first values)
      (throw (apollo-bad-request (str "The '" param-name "' search parameter may only be specified once."))))))


(defn- json-search-param-once
  [opts pairs param-name]
  (when-let [value (search-param-once pairs param-name)]
    (let [parsed (try
                   (read-json-str opts value)
                   (catch StackOverflowError _
                     (throw (apollo-bad-request (str "The " param-name " search parameter contains invalid JSON."))))
                   (catch Exception _
                     (throw (apollo-bad-request (str "The " param-name " search parameter contains invalid JSON.")))))]
      (when-not (map? parsed)
        (throw (apollo-bad-request (str "The " param-name " search parameter should contain a JSON-encoded object."))))
      parsed)))


(defn- parse-apollo-request
  "Parses a Ring request with Apollo Server's HTTP request validation."
  [request {:keys [max-body-bytes allow-batch? max-batch-size] :as opts}]
  (case (:request-method request)
    :post
    (let [content-type (get-header request "content-type")
          text (read-body-string request (or max-body-bytes default-max-body-bytes))
          body (if (and (some? content-type) (json-media-type? content-type))
                 (if (= "" text)
                   {}
                   (try
                     (read-json-str opts text)
                     (catch StackOverflowError _
                       (throw (ex-info "Malformed JSON in request body"
                                       {:grafir/error-kind :malformed-json
                                        :grafir/http-status 400
                                        :grafir/public? true
                                        :extensions {:code "BAD_REQUEST"}})))
                     (catch Exception _
                       (throw (ex-info "Malformed JSON in request body"
                                       {:grafir/error-kind :malformed-json
                                        :grafir/http-status 400
                                        :grafir/public? true
                                        :extensions {:code "BAD_REQUEST"}})))))
                 text)]
      (if (sequential? body)
        (if allow-batch?
          {:batch (mapv apollo-request-object
                        (check-batch! (vec body) (or max-batch-size default-max-batch-size)))}
          (throw (apollo-bad-request "Operation batching disabled.")))
        (apollo-request-object body)))

    :get
    (let [content-type (get-header request "content-type")]
      (when (and (some? content-type) (not= "application/json" (mime-essence content-type)))
        (throw (apollo-bad-request "GET requests may not have a content-type header other than application/json."
                                   415)))
      (let [pairs (query-pairs (:query-string request))
            query (search-param-once pairs "query")
            operation-name (search-param-once pairs "operationName")
            variables (json-search-param-once opts pairs "variables")
            extensions (json-search-param-once opts pairs "extensions")
            pq (when (map? extensions) (get (string-keys extensions) "persistedQuery"))
            pq (when (map? pq) (string-keys pq))]
        {:query query
         :operation-name operation-name
         :variables variables
         :persisted-query pq
         :persisted-hash (get pq "sha256Hash")}))

    (throw (method-not-allowed (:request-method request)))))


(defn- parse-graphql-request
  [request opts]
  (if (= :apollo (:request-dialect opts))
    (parse-apollo-request request opts)
    (parse-grafir-request request opts)))


;; ---------------------------------------------------------------------------
;; CSRF Prevention
;; ---------------------------------------------------------------------------

(def default-csrf-request-headers
  "Headers whose non-empty presence makes a request preflighted for
   :csrf-prevention (the Apollo Server defaults)."
  ["x-apollo-operation-name" "apollo-require-preflight"])


(def ^:private simple-content-types
  #{"application/x-www-form-urlencoded" "multipart/form-data" "text/plain"})


(defn- check-csrf!
  "Rejects a request a browser could send cross-site without a CORS
   preflight: one without a Content-Type header, or whose Content-Type
   essence is a CORS-safelisted type, and without a non-empty value for one
   of the configured request headers."
  [request csrf-prevention]
  (when csrf-prevention
    (let [headers (or (when (map? csrf-prevention) (:request-headers csrf-prevention))
                      default-csrf-request-headers)
          content-type (get-header request "content-type")
          essence (when (some? content-type) (mime-essence content-type))]
      (when-not (or (and (some? content-type)
                         (or (nil? essence) (not (contains? simple-content-types essence))))
                    (some #(seq (get-header request %)) headers))
        (throw (ex-info (str "This operation has been blocked as a potential Cross-Site Request Forgery "
                             "(CSRF). Please either specify a 'content-type' header (with a type that "
                             "is not one of " (str/join ", " (sort simple-content-types)) ") or provide "
                             "a non-empty value for one of the following headers: "
                             (str/join ", " headers) "\n")
                        {:grafir/error-kind :csrf
                         :grafir/http-status 400
                         :grafir/public? true
                         :extensions {:code "BAD_REQUEST"}}))))))


(defn- not-acceptable
  [media-types]
  (ex-info (str "An 'accept' header was provided for this request which does not accept "
                (str/join " or " (map content-type-header media-types)))
           {:grafir/error-kind :not-acceptable
            :grafir/http-status 406
            :grafir/public? true
            :extensions {:code "BAD_REQUEST"}}))


;; ---------------------------------------------------------------------------
;; Document Resolution and Automatic Persisted Queries
;; ---------------------------------------------------------------------------

(defn- untrusted
  [message]
  (ex-info message {:grafir/error-kind :untrusted-document
                    :grafir/public? true
                    :extensions {:code "UNTRUSTED_DOCUMENT"}}))


(def default-apq-max-entries
  "Default number of documents an :apq cache keeps."
  1000)


(defn- apq-cache
  "The cache atom of an :apq option: {:entries {hash query} :order queue}."
  [apq]
  (when apq
    (or (when (map? apq) (:cache apq))
        (throw (ex-info ":apq must be a map with a :cache atom (see grafir.http/apq-cache-atom)"
                        {:grafir/error :invalid-option})))))


(defn apq-cache-atom
  "Creates the in-memory store of an :apq option."
  []
  (atom {:entries {} :order clojure.lang.PersistentQueue/EMPTY}))


(defn- apq-lookup
  [apq query-hash]
  (some-> (apq-cache apq) deref :entries (get query-hash)))


(defn- apq-register!
  "Stores query under query-hash, evicting the oldest entries beyond
   :max-entries."
  [apq query-hash query]
  (let [max-entries (long (or (:max-entries apq) default-apq-max-entries))]
    (swap! (apq-cache apq)
           (fn [{:keys [entries order] :as state}]
             (if (contains? entries query-hash)
               state
               (loop [entries (assoc entries query-hash query)
                      order (conj order query-hash)]
                 (if (> (count entries) max-entries)
                   (recur (dissoc entries (peek order)) (pop order))
                   {:entries entries :order order})))))))


(defn- persisted-query-not-found
  [apq]
  (ex-info "PersistedQueryNotFound"
           (cond-> {:grafir/error-kind :untrusted-document
                    :grafir/public? true
                    :extensions {:code "PERSISTED_QUERY_NOT_FOUND"}}
             apq (assoc :grafir/http-status 200
                        :grafir/http-headers {"cache-control" "private, no-cache, must-revalidate"}))))


(defn- apq-error
  "An APQ protocol error answered as Apollo Server does (HTTP 400, an error
   without a code, so INTERNAL_SERVER_ERROR)."
  [message]
  (ex-info message {:grafir/error-kind :apq
                    :grafir/http-status 400
                    :grafir/public? true
                    :extensions {:code "INTERNAL_SERVER_ERROR"}}))


(defn- resolve-document-input
  "Resolves the document to plan, as {:document doc-input :register hash?}:

   - documentId: the registered entry, or UNTRUSTED_DOCUMENT.
   - Apollo APQ hash (extensions.persistedQuery.sha256Hash): the registered
     entry (a :trusted-store entry, or a document of the :apq cache); when
     unregistered, PERSISTED_QUERY_NOT_FOUND if no query was sent (the Apollo
     APQ signal to retry with the full query), otherwise the accompanying
     query unless :trusted-only? (UNTRUSTED_DOCUMENT). With :apq the
     extension must have version 1 and a sent query must hash to the sent
     sha256Hash; the query is registered once it validates.
   - otherwise the ad-hoc query, unless :trusted-only?."
  [{:keys [trusted-store trusted-only? apq request-dialect]} {:keys [query document-id persisted-query persisted-hash]}]
  (let [has-query? (and (string? query) (not (str/blank? query)))]
    (cond
      (some? document-id)
      {:document (if trusted-store
                   (plan/resolve-trusted trusted-store document-id)
                   (throw (untrusted "Trusted documents store is not configured")))}

      (and apq (some? persisted-query))
      (do
        (when-not (= 1 (get persisted-query "version"))
          (throw (apq-error "Unsupported persisted query version")))
        (cond
          (not has-query?)
          {:document (or (when trusted-store (plan/find-trusted trusted-store persisted-hash))
                         (when-not trusted-only? (apq-lookup apq persisted-hash))
                         (throw (persisted-query-not-found apq)))}

          (not= persisted-hash (plan/sha256-hex query))
          (throw (apq-error "provided sha does not match query"))

          :else
          {:document (or (when trusted-store (plan/find-trusted trusted-store persisted-hash))
                         (if trusted-only?
                           (throw (untrusted (str "Untrusted GraphQL document: " (pr-str persisted-hash))))
                           query))
           :register persisted-hash}))

      (some? persisted-hash)
      {:document (or (when trusted-store
                       (plan/find-trusted trusted-store persisted-hash))
                     (cond
                       (not has-query?)
                       (throw (persisted-query-not-found nil))

                       trusted-only?
                       (throw (untrusted (str "Untrusted GraphQL document: " (pr-str persisted-hash))))

                       :else
                       query))}

      trusted-only?
      (throw (untrusted "Ad-hoc queries are not allowed; provide a registered documentId"))

      has-query?
      {:document query}

      (= :apollo request-dialect)
      (throw (apollo-bad-request "GraphQL operations must contain a non-empty `query` or a `persistedQuery` extension."))

      :else
      (throw (ex-info "Missing GraphQL query"
                      {:grafir/error-kind :syntax
                       :grafir/public? true})))))


;; ---------------------------------------------------------------------------
;; Planning
;; ---------------------------------------------------------------------------

(def ^:private ^:const max-timeout-ms
  4611686018427)


(defn- deadline-from
  [timeout-ms]
  (when (some? timeout-ms)
    (when (or (not (number? timeout-ms))
              (and (float? timeout-ms) (Double/isNaN (double timeout-ms))))
      (throw (ex-info (str "Invalid :timeout-ms option: " (pr-str timeout-ms))
                      {:grafir/error-kind :invalid-option})))
    (let [clamped (cond
                    (>= timeout-ms max-timeout-ms) max-timeout-ms
                    (<= timeout-ms (- max-timeout-ms)) (- max-timeout-ms)
                    :else (long (Math/ceil (double timeout-ms))))]
      (unchecked-add (System/nanoTime) (* clamped 1000000)))))


(defn- remaining-deadline-ms
  [deadline-ns]
  (when (some? deadline-ns)
    (long (Math/ceil (/ (double (unchecked-subtract (long deadline-ns) (System/nanoTime)))
                        1000000.0)))))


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
      (throw (ex-info "GraphQL document validation failed"
                      {:grafir/error-kind :validation
                       :grafir/public? true
                       :errors errs})))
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
    (ex-info "GET requests only support query operations, not mutation operations"
             {:grafir/error-kind :method-not-allowed
              :grafir/http-status 405
              :grafir/http-headers {"allow" "POST"}
              :grafir/public? true
              :extensions {:code "BAD_REQUEST"}})
    (ex-info "Mutations are not allowed over HTTP GET"
             {:grafir/error-kind :method-not-allowed
              :grafir/http-status 405
              :grafir/http-headers {"allow" "POST"}
              :grafir/public? true
              :extensions {:code "METHOD_NOT_ALLOWED"}})))


(defn- plan-gql-request
  "Plans one GraphQL request: resolves its document, parses and validates it,
   registers an APQ document, rejects a Mutation over GET (before variable
   coercion), and plans the selected operation."
  [schema {:keys [max-cost limits apq] :as opts} request gql-req ctx deadline-ns]
  (let [{:keys [document register]} (resolve-document-input opts gql-req)
        doc-input (if (string? document)
                    (prevalidated-document schema limits deadline-ns document)
                    document)
        _ (when register
            (apq-register! apq register (:query gql-req)))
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
                            (exec/rethrow-if-fatal! t)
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
    (check-csrf! request csrf-prevention)
    (let [gql-req (parse-graphql-request request opts)]
      (when (and reject-unacceptable?
                 (nil? (negotiate-media-type request (or media-types default-media-types))))
        (throw (not-acceptable (or media-types default-media-types))))
      {:gql-req gql-req
       :ctx (if (fn? context-fn) (context-fn request) {})})
    (catch Throwable t
      (exec/rethrow-if-fatal! t)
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
      (let [deadline-ns (deadline-from (request-timeout-ms opts request))]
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
        (exec/rethrow-if-fatal! t)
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
    (json-response opts status media-type (response-body opts result)
                   (merge result-headers ext-headers))))


(defn- error-response-from-throwable
  "Builds the HTTP error response for a request-level exception. Unexpected
   exceptions are masked, reported to on-error, and answered with HTTP 500.
   graphql-stage? adds :result-headers."
  [{:keys [on-error result-headers error-response-fn] :as opts} request media-type graphql-stage? ^Throwable t]
  (let [data (ex-data t)
        explicit-status (:grafir/http-status data)
        [errors public?] (exec/format-request-errors t)
        status (cond
                 (some? explicit-status) explicit-status
                 (not public?) 500
                 :else (request-error-http-status opts media-type))
        response (json-response opts status media-type (response-body opts {:errors errors})
                                (merge (when graphql-stage? result-headers)
                                       (:grafir/http-headers data)))]
    (when-not public?
      (exec/report-error! on-error t {:phase :http}))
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
  (let [media-types (or media-types default-media-types)]
    (or (negotiate-media-type request media-types) (first media-types))))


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
   (fn [handler]
     (fn [request]
       (let [media-type (response-media-type opts request)]
         (try
           (let [enriched (compute-request-plan schema opts request)]
             (handler enriched))
           (catch Throwable t
             (exec/rethrow-if-fatal! t)
             (stage-error-response opts request media-type t))))))))


(defn- execute-batch
  "Executes planned batch entries in order under one shared deadline and
   returns the vector of GraphQL responses."
  [schema {:keys [on-event on-error wrap-mutation error-locations?] :as opts} entries ctx adapter-ctx deadline-ns]
  (mapv (fn [{p :plan err :error}]
          (if err
            (let [[errors public?] (exec/format-request-errors err)]
              (when-not public?
                (exec/report-error! on-error err {:phase :http}))
              (response-body opts {:errors errors}))
            (let [remaining (remaining-deadline-ms deadline-ns)]
              (response-body
                opts
                (if (and (some? remaining) (<= (long remaining) 0))
                  {:errors [{:message "Execution timed out"
                             :extensions {:code "TIMEOUT"}}]}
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
                    it, or beyond a larger declared Content-Length)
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
   - :apq           {:cache (apq-cache-atom) :max-entries n} enables Apollo
                    automatic persisted query registration: a query sent with
                    extensions.persistedQuery {version 1, sha256Hash} must
                    hash to sha256Hash and is registered once it validates
                    (the oldest of more than :max-entries, default 1000, are
                    evicted); a hash alone runs the registered document or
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
                      (exec/rethrow-if-fatal! t)
                      (throw (graphql-stage-error (:grafir/ctx enriched) t)))))
              ctx (or (:grafir/ctx enriched)
                      (when (fn? (:context-fn opts))
                        ((:context-fn opts) enriched))
                      {})
              adapter-ctx (merge adapter-ctx
                                 (when (fn? adapter-ctx-fn)
                                   (adapter-ctx-fn enriched ctx)))
              deadline-ns (or (:grafir/deadline-ns enriched)
                              (deadline-from timeout-ms))]
          (if (contains? enriched :grafir/batch)
            (json-response opts 200 media-type
                           (execute-batch schema opts (:grafir/batch enriched) ctx adapter-ctx deadline-ns)
                           (:result-headers opts))
            (let [compiled-plan (:grafir/plan enriched)
                  remaining (remaining-deadline-ms deadline-ns)
                  exec-result (if (and (some? remaining) (<= (long remaining) 0))
                                {:errors [{:message "Execution timed out"
                                           :extensions {:code "TIMEOUT"}}]}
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
          (exec/rethrow-if-fatal! t)
          (stage-error-response opts request media-type t))))))
