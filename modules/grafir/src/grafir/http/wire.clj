(ns ^:no-doc grafir.http.wire
  "Header access, Accept negotiation, and response encoding."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]))


(set! *warn-on-reflection* true)


(defn get-header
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


(defn- split-unquoted
  "Split a header outside quoted strings, skipping escaped characters in quotes."
  [^String s delimiter]
  (let [n (.length s)
        delimiter (char delimiter)]
    (loop [i 0 start 0 quoted? false parts []]
      (if (>= i n)
        (conj parts (subs s start))
        (let [c (.charAt s i)]
          (cond
            (and quoted? (= c \\)) (recur (+ i 2) start true parts)
            (= c \") (recur (inc i) start (not quoted?) parts)
            (and (not quoted?) (= c delimiter))
            (recur (inc i) (inc i) false (conj parts (subs s start i)))
            :else (recur (inc i) start quoted? parts)))))))


(def ^:private media-token #"[a-zA-Z0-9!#$%&'*+.^_|\x60~-]+")


(defn parse-accept
  "Parses an Accept header into media ranges [{:type :subtype :q}] (lower
   case, q defaulting to 1.0). Malformed ranges are skipped."
  [accept]
  (into []
        (keep (fn [part]
                (let [[range & params] (map str/trim (split-unquoted part \;))
                      [t st] (str/split range #"/" 2)]
                  (when (and st (re-matches media-token t) (re-matches media-token st))
                    {:type (str/lower-case t)
                     :subtype (str/lower-case st)
                     :q (or (some (fn [p]
                                    (let [[k v] (map str/trim (str/split p #"=" 2))]
                                      (when (and (= "q" (str/lower-case k)) (some? v))
                                        (parse-q v))))
                                  params)
                            1.0)}))))
        (split-unquoted accept \,)))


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


(defn content-type-header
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


(defn response-body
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


(defn json-response
  ([opts status media-type value]
   (json-response opts status media-type value nil))
  ([opts status media-type value headers]
   {:status status
    :headers (merge {"content-type" (content-type-header media-type)} headers)
    :body (encode-body opts value)}))
