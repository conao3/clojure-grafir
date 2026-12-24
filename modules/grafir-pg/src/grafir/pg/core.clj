(ns grafir.pg.core
  "Public API facade for io.github.conao3/grafir-pg."
  (:require
    [grafir.pg.adapter :as pg-adapter]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.sql :as pg-sql]
    [grafir.pg.sql.cursor :as pg-sql-cursor]))


(defn adapter
  "Creates a PostgreSQL DataSourceAdapter for registration under :adapters {:pg ...}.

   Options:
   - :pg/datasource        javax.sql.DataSource (or :datasource)
   - :pg/consistent-read?  run multi-step read operations in one REPEATABLE
                           READ READ ONLY snapshot (overridable per request
                           through :adapter-ctx)
   - :max-offset           default maximum :offset argument (10000)
   - :type-mappers         custom PostgreSQL types:
                           {kw {:sql \"name\" :encode f :decode f :to-string f :graphql kw}}"
  ([]
   (pg-adapter/make-adapter))
  ([opts]
   (pg-adapter/make-adapter opts)))


(defn with-consistent-read
  "Executes (f tx) inside a REPEATABLE READ READ ONLY PostgreSQL transaction
   snapshot on datasource, propagating optional :timeout-ms."
  ([datasource f]
   (pg-exec/with-consistent-read datasource f))
  ([datasource opts f]
   (pg-exec/with-consistent-read datasource opts f)))


(defn compile-root-select
  "Compiles a root PostgreSQL SELECT query into a parameterized [sql & params]
   vector without requiring a database connection."
  [spec]
  (pg-sql/compile-root-select spec))


(defn compile-child-batch-select
  "Compiles a per-level child batch PostgreSQL query with per-parent Top-N
   (unnest CROSS JOIN LATERAL) into a parameterized [sql & params] vector
   without requiring a database connection."
  [spec]
  (pg-sql/compile-child-batch-select spec))


(defn encode-cursor
  "Encodes a keyset pagination cursor map into a URL-safe Base64 string."
  [cursor-map]
  (pg-sql-cursor/encode-cursor cursor-map))


(defn decode-cursor
  "Decodes a URL-safe Base64 keyset pagination cursor string into a Clojure map."
  [cursor-str]
  (pg-sql-cursor/decode-cursor cursor-str))
