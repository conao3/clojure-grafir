(ns ^:no-doc grafir.pg.sql.sort
  "Resolves :sort arguments and compiles ORDER BY and keyset predicates."
  (:require
    [clojure.string :as str]
    [grafir.error :as error]
    [grafir.pg.sql.cursor :as cursor]
    [grafir.pg.sql.value :as value]
    [grafir.pg.types :as types]))


(set! *warn-on-reflection* true)


(defn- normalize-sorts-spec
  [sorts-spec]
  (cond
    (nil? sorts-spec) {}
    (map? sorts-spec)
    (into {}
          (map (fn [[k v]]
                 [k (if (map? v)
                      (assoc v :column (or (:column v) k))
                      {:column v})]))
          sorts-spec)
    (or (set? sorts-spec) (sequential? sorts-spec))
    (into {} (map (fn [k] [k {:column k}])) sorts-spec)
    :else
    (throw (ex-info (str "Invalid :pg/sorts specification: " (pr-str sorts-spec))
                    {:grafir/error :invalid-sort-spec}))))


(defn- invalid-sort!
  [msg data]
  (throw (error/bad-user-input msg :invalid-sort data)))


(defn- normalize-sort-dir
  [dir]
  (let [s (cond
            (nil? dir) "asc"
            (keyword? dir) (name dir)
            (string? dir) dir
            :else nil)]
    (case (some-> s str/lower-case)
      "asc" :asc
      "desc" :desc
      (invalid-sort! (str "Invalid sort direction: " (pr-str dir)) {:dir dir}))))


(defn- normalize-sort-by
  [by]
  (cond
    (keyword? by) by
    (and (string? by) (seq by)) (keyword by)
    :else (invalid-sort! (str "Invalid sort field: " (pr-str by)) {:sort by})))


(defn normalize-sort-arg
  "Normalizes a GraphQL sort argument into {:by keyword :dir :asc|:desc}, or nil
   when absent. Accepts {:by f :dir d} maps (string or keyword keys), [f d]
   pairs, a one-element list of such maps, and bare field names. Field names
   may be strings (GraphQL enum values) or keywords, and directions are
   case-insensitive (ASC, desc, :asc). Throws BAD_USER_INPUT otherwise."
  [sort-arg]
  (cond
    (nil? sort-arg) nil
    (map? sort-arg) {:by (normalize-sort-by (value/map-get sort-arg :by))
                     :dir (normalize-sort-dir (value/map-get sort-arg :dir))}
    (and (sequential? sort-arg) (= 1 (count sort-arg)) (map? (first sort-arg)))
    (normalize-sort-arg (first sort-arg))
    (and (sequential? sort-arg) (<= 1 (count sort-arg) 2))
    {:by (normalize-sort-by (first sort-arg))
     :dir (normalize-sort-dir (second sort-arg))}
    (or (keyword? sort-arg) (string? sort-arg)) {:by (normalize-sort-by sort-arg) :dir :asc}
    :else (invalid-sort! (str "Invalid sort argument: " (pr-str sort-arg)) {:sort sort-arg})))


(defn lookup-sort-spec
  "Returns [allowlist-key spec] for a normalized sort field in sorts-spec,
   matching exactly first and then case-insensitively, or nil."
  [sorts-spec by]
  (let [allowed (normalize-sorts-spec sorts-spec)]
    (if-let [spec (get allowed by)]
      [by spec]
      (let [lname (str/lower-case (name by))]
        (first (filter (fn [[k _]] (= lname (str/lower-case (name k))))
                       (sort-by (comp name key) allowed)))))))


(defn resolve-sort
  "Validates and resolves the active sort specification {:by :column :dir :pg-type}
   against sorts-spec and pk."
  [sorts-spec sort-arg pk col-types]
  (if-let [{:keys [by dir]} (normalize-sort-arg sort-arg)]
    (let [[k spec] (lookup-sort-spec sorts-spec by)]
      (when-not spec
        (invalid-sort! (str "Sort column is not in allowlist: " (pr-str by)) {:sort by}))
      (let [col (:column spec)]
        {:by k
         :column col
         :dir dir
         :pg-type (or (:pg-type spec) (get col-types col))}))
    {:by pk
     :column pk
     :dir :asc
     :pg-type (get col-types pk)}))


(defn compile-order-by
  [{:keys [column dir]} pk table-alias]
  (let [dir-sql (if (= :desc dir) "DESC" "ASC")]
    (if (= column pk)
      (str (types/quote-qualified table-alias pk) " " dir-sql)
      (str (types/quote-qualified table-alias column) " " dir-sql " NULLS LAST, "
           (types/quote-qualified table-alias pk) " ASC"))))


(defn compile-cursor-predicate
  "Compiles the keyset predicate for rows after cursor under the ordering
   emitted by compile-order-by (sort column NULLS LAST, then pk ASC)."
  [cursor sort-info pk pk-type table-alias]
  (let [decoded (if (string? cursor) (cursor/decode-cursor cursor) cursor)
        _ (when-not (and (map? decoded) (some? (:pk decoded)))
            (throw (error/bad-user-input "Cursor must contain :pk" :invalid-cursor {})))
        raw-pk (:pk decoded)
        _ (when-not (cursor/cursor-scalar? raw-pk)
            (throw (error/bad-user-input "Cursor :pk must be a scalar value" :invalid-cursor {})))
        pk-col-sql (types/quote-qualified table-alias pk)
        pk-val (value/encode-user-value pk-type raw-pk :invalid-cursor)
        {:keys [column dir pg-type]} sort-info
        cmp (if (= :desc dir) "<" ">")]
    (if (= column pk)
      {:sql (str pk-col-sql " " cmp " ?")
       :params [pk-val]}
      (do
        (when-not (contains? decoded :v)
          (throw (error/bad-user-input "Cursor must contain :v for non-PK sort" :invalid-cursor {})))
        (let [sort-col-sql (types/quote-qualified table-alias column)
              raw-v (:v decoded)]
          (when (and (some? raw-v) (not (cursor/cursor-scalar? raw-v)))
            (throw (error/bad-user-input "Cursor :v must be a scalar value or null" :invalid-cursor {})))
          (if (nil? raw-v)
            ;; Inside the trailing NULL group only the pk tiebreaker advances.
            {:sql (str "(" sort-col-sql " IS NULL AND " pk-col-sql " > ?)")
             :params [pk-val]}
            (let [sort-val (value/encode-user-value pg-type raw-v :invalid-cursor)]
              {:sql (str "(" sort-col-sql " " cmp " ? OR (" sort-col-sql " = ? AND " pk-col-sql " > ?)"
                         " OR " sort-col-sql " IS NULL)")
               :params [sort-val sort-val pk-val]})))))))
