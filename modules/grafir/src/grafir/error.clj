(ns ^:no-doc grafir.error
  "Catalog of the public GraphQL errors and the only place that decides which
   exceptions a client may see.

   An exception is public when its ex-data has {:grafir/public? true} or one of
   the public :grafir/error-kind values. Everything else is masked as
   INTERNAL_SERVER_ERROR and reported to :on-error. docs/errors.md documents
   the catalog for users.")


(set! *warn-on-reflection* true)


(def codes
  "Every extensions.code grafir and grafir-pg emit -> when it occurs. A field
   :deny-code and the extensions of an application exception add their own."
  {"BAD_REQUEST" "The HTTP request is rejected by CSRF prevention, Accept negotiation, or the Apollo dialect."
   "BAD_USER_INPUT" "A variable, argument, cursor, filter, or sort value is invalid."
   "BATCH_LIMIT_EXCEEDED" "An HTTP batch has more operations than :max-batch-size."
   "BUDGET_EXCEEDED" "The planned work exceeds :budget."
   "CANCELLED" "The executing thread was interrupted."
   "COST_LIMIT_EXCEEDED" "The static cost bound exceeds :max-cost."
   "FORBIDDEN" "The principal is not authorized."
   "GRAPHQL_PARSE_FAILED" "The document has a syntax error."
   "GRAPHQL_VALIDATION_FAILED" "The document is invalid for the schema or exceeds a :limits bound."
   "INTERNAL_SERVER_ERROR" "An unexpected exception was masked, or an APQ protocol violation."
   "INTROSPECTION_DISABLED" "The schema has :introspection? false."
   "LIST_LIMIT_EXCEEDED" "A list result has more items than :list-max."
   "METHOD_NOT_ALLOWED" "The HTTP method cannot run the operation."
   "OPERATION_RESOLUTION_FAILURE" "The operation name does not select one operation."
   "PAYLOAD_TOO_LARGE" "The HTTP body exceeds :max-body-bytes."
   "PERSISTED_QUERY_NOT_FOUND" "The APQ hash is not registered and no query was sent."
   "PLAN_CTX_MISMATCH" "A Plan IR without a source was planned for another ctx."
   "PLAN_INPUT_MISMATCH" "A Plan IR without a source was planned for other variables or another operation name."
   "TIMEOUT" "The request deadline passed."
   "UNAUTHENTICATED" "Authorization was denied and ctx has no principal."
   "UNSUPPORTED_MEDIA_TYPE" "The request Content-Type is not supported."
   "UNTRUSTED_DOCUMENT" "The document is not in the trusted store."})


(def default-codes
  "Error kind -> the code an error of that kind carries unless it sets its own."
  {:cancelled "CANCELLED"
   :coercion "BAD_USER_INPUT"
   :limit "GRAPHQL_VALIDATION_FAILED"
   :list-limit "LIST_LIMIT_EXCEEDED"
   :operation-selection "OPERATION_RESOLUTION_FAILURE"
   :plan-ctx-mismatch "PLAN_CTX_MISMATCH"
   :plan-input-mismatch "PLAN_INPUT_MISMATCH"
   :syntax "GRAPHQL_PARSE_FAILED"
   :timeout "TIMEOUT"
   :untrusted-document "UNTRUSTED_DOCUMENT"
   :validation "GRAPHQL_VALIDATION_FAILED"})


(def ^:private public-kinds
  "Error kinds that are public without an explicit :grafir/public? true."
  #{:syntax :limit :coercion :cost-limit :operation-selection
    :untrusted-document :timeout :cancelled :malformed-json :method-not-allowed
    :unsupported-media-type :payload-too-large :plan-ctx-mismatch
    :plan-input-mismatch})


(def ^:private public-errors
  "Values of :grafir/error that are public without :grafir/public? true."
  #{:masked-column-in-filter :masked-column-in-sort :masked-column-in-cursor})


;; ---------------------------------------------------------------------------
;; Constructors
;; ---------------------------------------------------------------------------

(defn public-error
  "Returns a public ex-info of an error kind.

   opts:
   - :code       extensions.code (default: the kind's entry in default-codes)
   - :extensions extra extensions merged after :code
   - :data       extra ex-data, such as :grafir/http-status
   - :cause      the causing Throwable"
  ([kind message]
   (public-error kind message nil))
  ([kind message {:keys [code extensions data cause]}]
   (let [code (or code (get default-codes kind))]
     (ex-info message
              (cond-> (merge data {:grafir/public? true})
                (some? kind) (assoc :grafir/error-kind kind)
                (some? code) (assoc :extensions (merge {:code code} extensions)))
              cause))))


(defn bad-user-input
  "Returns a public BAD_USER_INPUT ex-info tagged {:grafir/error error-kw}."
  ([message error-kw data]
   (bad-user-input message error-kw data nil))
  ([message error-kw data cause]
   (public-error nil message {:code "BAD_USER_INPUT"
                              :data (assoc data :grafir/error error-kw)
                              :cause cause})))


(defn validation-error
  "Returns the ex-info of a document that failed validation with errs."
  [errs]
  (ex-info "GraphQL document validation failed"
           {:grafir/error-kind :validation
            :grafir/public? true
            :errors errs}))


(defn cancelled-error
  ([]
   (cancelled-error nil))
  ([cause]
   (public-error :cancelled "Execution cancelled" {:cause cause})))


(defn timeout-error
  []
  (public-error :timeout "Execution timed out"))


;; ---------------------------------------------------------------------------
;; Catch boundaries
;; ---------------------------------------------------------------------------

(defn rethrow-if-fatal!
  "Rethrows fatal JVM errors (ThreadDeath and VirtualMachineError other than
   StackOverflowError) that must never be caught by request or field boundaries."
  [^Throwable t]
  (when (or (instance? ThreadDeath t)
            (and (instance? VirtualMachineError t)
                 (not (instance? StackOverflowError t))))
    (throw t)))


(defn rethrow-if-abort!
  "Rethrows fatal errors, thread interruption, timeout, and cancellation, which
   end the whole request instead of one field."
  [^Throwable t]
  (rethrow-if-fatal! t)
  (when (instance? InterruptedException t)
    (.interrupt (Thread/currentThread))
    (throw (cancelled-error t)))
  (when (contains? #{:timeout :cancelled} (:grafir/error-kind (ex-data t)))
    (throw t)))


(defn- public-exception?
  [^Throwable t]
  (true? (:grafir/public? (ex-data t))))


(defn report-error!
  "Invokes the :on-error hook (if any) for an unexpected (non-public) exception."
  [on-error ^Throwable t info]
  (when (and (fn? on-error) (not (public-exception? t)))
    (try
      (on-error (assoc info :throwable t))
      (catch Throwable hook-err
        (rethrow-if-fatal! hook-err)
        nil))))


;; ---------------------------------------------------------------------------
;; GraphQL error maps
;; ---------------------------------------------------------------------------

(def ^:private internal-error
  {:message "Internal server error"
   :extensions {:code "INTERNAL_SERVER_ERROR"}})


(defn format-field-error
  "Converts an exception thrown during field execution into a safe GraphQL
   error map. Preserves :message and :extensions only when {:grafir/public? true}.
   Reports unexpected exceptions to on-error."
  [on-error ^Throwable t path step-id]
  (let [data (ex-data t)]
    (if (public-exception? t)
      (cond-> {:message (or (.getMessage t) "Error")
               :path (vec path)}
        (some? (:extensions data)) (assoc :extensions (:extensions data)))
      (do
        (report-error! on-error t {:path (vec path)
                                   :step step-id
                                   :phase :execute})
        (assoc internal-error :path (vec path))))))


(defn- with-default-code
  [err code]
  (if (and code (nil? (get-in err [:extensions :code])))
    (assoc-in err [:extensions :code] code)
    err))


(defn format-request-errors
  "Converts a pre-execution exception into a vector of GraphQL error maps.
   Returns [errors public?]: public? is false for unexpected internal errors."
  [^Throwable t]
  (let [data (ex-data t)
        ekind (:grafir/error-kind data)]
    (cond
      (and (= :validation ekind) (seq (:errors data)))
      [(mapv #(with-default-code % (get default-codes :validation)) (:errors data)) true]

      (or (contains? public-kinds ekind)
          (contains? public-errors (:grafir/error data))
          (public-exception? t))
      [[(cond-> {:message (or (.getMessage t) "Request error")}
          (seq (:locations data)) (assoc :locations (:locations data))
          (some? (:extensions data)) (assoc :extensions (:extensions data))
          (and (= :coercion ekind) (seq (:path data)))
          (assoc-in [:extensions :argumentPath] (vec (:path data)))
          true (with-default-code (get default-codes ekind)))]
       true]

      :else
      [[internal-error] false])))


(defn format-pre-exec-error
  "Error maps of an exception that ends the request during phase. Reports
   unexpected exceptions to on-error."
  [on-error phase ^Throwable t]
  (rethrow-if-fatal! t)
  (let [t (if (instance? InterruptedException t)
            (do (.interrupt (Thread/currentThread)) (cancelled-error t))
            t)
        [errors public?] (format-request-errors t)]
    (when-not public?
      (report-error! on-error t {:phase phase}))
    errors))
