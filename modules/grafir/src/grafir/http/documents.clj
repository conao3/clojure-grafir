(ns ^:no-doc grafir.http.documents
  "Document resolution: Trusted Documents, automatic persisted queries, and
   ad-hoc queries."
  (:require
    [clojure.string :as str]
    [grafir.error :as error]
    [grafir.http.request :as request]
    [grafir.plan :as plan])
  (:import
    (java.nio.charset
      StandardCharsets)))


(set! *warn-on-reflection* true)


(defn- untrusted
  [message]
  (error/public-error :untrusted-document message))


(def default-apq-max-entries
  "Default number of documents an :apq cache keeps."
  1000)


(def default-apq-max-entry-bytes
  "Default maximum UTF-8 size in bytes of one document an :apq cache keeps."
  65536)


(defn validate-apq!
  "Validates an :apq option when the handler is built."
  [apq]
  (when (some? apq)
    (when-not (and (map? apq) (instance? clojure.lang.IAtom (:cache apq)))
      (throw (ex-info ":apq must be a map with a :cache atom (see grafir.http/apq-cache-atom)"
                      {:grafir/error :invalid-option
                       :option :apq})))
    (doseq [k [:max-entries :max-entry-bytes]
            :when (contains? apq k)]
      (when-not (pos-int? (get apq k))
        (throw (ex-info (str ":apq " k " must be a positive integer")
                        {:grafir/error :invalid-option
                         :option :apq
                         :key k})))))
  apq)


(defn- apq-cache
  "The cache atom of an :apq option: {:entries {hash query} :order queue}."
  [apq]
  (when apq
    (:cache (validate-apq! apq))))


(defn apq-cache-atom
  "Creates the in-memory store of an :apq option."
  []
  (atom {:entries {} :order clojure.lang.PersistentQueue/EMPTY}))


(defn- apq-lookup
  [apq query-hash]
  (some-> (apq-cache apq) deref :entries (get query-hash)))


(defn apq-register!
  "Stores query under query-hash, evicting the oldest entries beyond
   :max-entries. A query larger than :max-entry-bytes is not stored, so its
   client keeps sending the full document."
  [apq query-hash ^String query]
  (let [max-entries (long (or (:max-entries apq) default-apq-max-entries))
        max-entry-bytes (long (or (:max-entry-bytes apq) default-apq-max-entry-bytes))]
    (when (and (<= (.length query) max-entry-bytes)
               (<= (alength (.getBytes query StandardCharsets/UTF_8)) max-entry-bytes))
      (swap! (apq-cache apq)
             (fn [{:keys [entries order] :as state}]
               (if (contains? entries query-hash)
                 state
                 (loop [entries (assoc entries query-hash query)
                        order (conj order query-hash)]
                   (if (> (count entries) max-entries)
                     (recur (dissoc entries (peek order)) (pop order))
                     {:entries entries :order order}))))))))


(defn- persisted-query-not-found
  [apq]
  (error/public-error :untrusted-document "PersistedQueryNotFound"
                      {:code "PERSISTED_QUERY_NOT_FOUND"
                       :data (when apq
                               {:grafir/http-status 200
                                :grafir/http-headers {"cache-control" "private, no-cache, must-revalidate"}})}))


(defn- apq-error
  "An APQ protocol error answered as Apollo Server does (HTTP 400, an error
   without a code, so INTERNAL_SERVER_ERROR)."
  [message]
  (error/public-error :apq message
                      {:code "INTERNAL_SERVER_ERROR"
                       :data {:grafir/http-status 400}}))


(defn resolve-document-input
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
      (throw (request/apollo-bad-request "GraphQL operations must contain a non-empty `query` or a `persistedQuery` extension."))

      :else
      (throw (ex-info "Missing GraphQL query"
                      {:grafir/error-kind :syntax
                       :grafir/public? true})))))
