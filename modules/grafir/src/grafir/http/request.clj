(ns ^:no-doc grafir.http.request
  "Ring request parsing for the :grafir and :apollo dialects, and CSRF
   prevention."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.error :as error]
    [grafir.http.wire :as wire])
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
  (error/public-error :malformed-json (str "Query parameter '" param-name "' must not be specified multiple times")
                      {:code "BAD_USER_INPUT"
                       :data {:grafir/http-status 400}}))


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
  (error/public-error :payload-too-large (str "Request body exceeds the maximum of " max-bytes " bytes")
                      {:code "PAYLOAD_TOO_LARGE"
                       :data {:grafir/http-status 413}}))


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
        declared (some-> (wire/get-header request "content-length") str/trim parse-long)]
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
  (if (fn? read-json)
    (read-json s)
    (json/read-str s :extra-data-fn
                   (fn [value remaining]
                     (if (re-matches #"[ \t\r\n]*" (slurp remaining))
                       value
                       (json/on-extra-throw value remaining))))))


(defn- parse-json-strict
  [opts s context-label]
  (try
    (read-json-str opts s)
    (catch StackOverflowError _
      (throw (error/public-error :malformed-json (str "Malformed JSON in " context-label)
                                 {:code "BAD_USER_INPUT"
                                  :data {:grafir/http-status 400}})))
    (catch Exception _
      (throw (ex-info (str "Malformed JSON in " context-label)
                      {:grafir/error-kind :malformed-json
                       :grafir/http-status 400
                       :grafir/public? true})))))


(defn- bad-request
  ([message]
   (bad-request message nil))
  ([message code]
   (error/public-error :malformed-json message
                       {:code code
                        :data {:grafir/http-status 400}})))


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
        _ (when (and (some? ext) (not (map? ext)))
            (throw (bad-request "GraphQL extensions must be a JSON object")))
        ext (string-keys ext)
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
      (let [ct (media-type (wire/get-header request "content-type"))
            body (:body request)]
        (when-not (contains? #{"application/json" "application/graphql"} ct)
          (throw (error/public-error :unsupported-media-type "POST requests require Content-Type application/json or application/graphql"
                                     {:code "UNSUPPORTED_MEDIA_TYPE"
                                      :data {:grafir/http-status 415}})))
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

(defn apollo-bad-request
  ([message]
   (apollo-bad-request message 400))
  ([message status]
   (error/public-error :bad-request message
                       {:code "BAD_REQUEST"
                        :data {:grafir/http-status status}})))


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
    (let [content-type (wire/get-header request "content-type")
          raw-body (:body request)
          pre-parsed? (or (map? raw-body) (sequential? raw-body))
          text (when-not pre-parsed?
                 (read-body-string request (or max-body-bytes default-max-body-bytes)))
          body (cond
                 ;; A body already decoded by upstream middleware: that
                 ;; middleware owns the body size limit.
                 pre-parsed? raw-body

                 (and (some? content-type) (json-media-type? content-type))
                 (if (= "" text)
                   {}
                   (try
                     (read-json-str opts text)
                     (catch StackOverflowError _
                       (throw (error/public-error :malformed-json "Malformed JSON in request body"
                                                  {:code "BAD_REQUEST"
                                                   :data {:grafir/http-status 400}})))
                     (catch Exception _
                       (throw (error/public-error :malformed-json "Malformed JSON in request body"
                                                  {:code "BAD_REQUEST"
                                                   :data {:grafir/http-status 400}})))))

                 :else text)]
      (if (sequential? body)
        (if allow-batch?
          {:batch (mapv apollo-request-object
                        (check-batch! (vec body) (or max-batch-size default-max-batch-size)))}
          (throw (apollo-bad-request "Operation batching disabled.")))
        (apollo-request-object body)))

    :get
    (let [content-type (wire/get-header request "content-type")]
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


(defn parse-graphql-request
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


(defn check-csrf!
  "Rejects a request a browser could send cross-site without a CORS
   preflight: one without a Content-Type header, or whose Content-Type
   essence is a CORS-safelisted type, and without a non-empty value for one
   of the configured request headers."
  [request csrf-prevention]
  (when csrf-prevention
    (let [headers (or (when (map? csrf-prevention) (:request-headers csrf-prevention))
                      default-csrf-request-headers)
          content-type (wire/get-header request "content-type")
          essence (when (some? content-type) (mime-essence content-type))]
      (when-not (or (and (some? content-type)
                         (or (nil? essence) (not (contains? simple-content-types essence))))
                    (some #(seq (wire/get-header request %)) headers))
        (throw (error/public-error :csrf (str "This operation has been blocked as a potential Cross-Site Request Forgery "
                                              "(CSRF). Please either specify a 'content-type' header (with a type that "
                                              "is not one of " (str/join ", " (sort simple-content-types)) ") or provide "
                                              "a non-empty value for one of the following headers: "
                                              (str/join ", " headers) "\n")
                                   {:code "BAD_REQUEST"
                                    :data {:grafir/http-status 400}}))))))


(defn not-acceptable
  [media-types]
  (error/public-error :not-acceptable (str "An 'accept' header was provided for this request which does not accept "
                                           (str/join " or " (map wire/content-type-header media-types)))
                      {:code "BAD_REQUEST"
                       :data {:grafir/http-status 406}}))
