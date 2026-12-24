# Query PostgreSQL

`grafir-pg` plans each relation level as one parameterized SQL statement. You can inspect that SQL with `explain` before connecting to a database.

Run the Clojure blocks in order in a REPL started with `clojure -M` at the repository root.

## Map tables to types

```clojure
(require '[grafir.core :as grafir]
         '[grafir.pg.core :as pg])

(def schema
  (grafir/compile-schema
    {:adapters {:pg (pg/adapter)}
     :types
     {:Query
      {:fields
       {:teams {:adapter :pg
                :type [:list :Team]
                :max 20
                :args {:filter {:type :TeamFilter}
                       :sort {:type :TeamSort}}
                :pg/filters {:name {:column :name :op :ilike}
                             :minBudget {:column :budget :op :>=}
                             :unfunded {:column :budget :op :is-null}}
                :pg/sorts {:name {:column :name} :budget {:column :budget}}}}}
      :TeamFilter {:kind :input-object
                   :fields {:name {:type :String}
                            :minBudget {:type :Int}
                            :unfunded {:type :Boolean}}}
      :TeamSort {:kind :input-object
                 :fields {:by {:type :String} :dir {:type :String}}}
      :Team
      {:adapter :pg
       :pg/table :teams
       :pg/pk :id
       :pg/pk-type :uuid
       :pg/columns {:tenant_id :uuid}
       :pg/row-authz [:= :tenant_id :ctx/tenant]
       :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                :name {:type :String :pg/type :text}
                :budget {:type :Int :pg/type :int4 :auth [:role :finance]}
                :players {:type [:list :Player]
                          :max 5
                          :pg/fk :team_id
                          :pg/row-authz [:= :active true]}}}
      :Player
      {:adapter :pg
       :pg/table :players
       :pg/pk :id
       :pg/pk-type :uuid
       :pg/columns {:team_id :uuid :tenant_id :uuid :active :bool}
       :pg/row-authz [:= :tenant_id :ctx/tenant]
       :fields {:id {:type [:non-null :ID] :pg/type :uuid}
                :name {:type :String :pg/type :text}}}}}))
```

`:pg/filters` and `:pg/sorts` are allowlists: a client can use only the columns listed there. `:pg/columns` declares columns that rules and joins read and clients never see.

## Inspect the SQL

```clojure
(def ctx {:user-id "u1" :tenant "7c9e6679-7425-40de-944b-e07fc1f90ae7"})

(defn sql [query ctx]
  (mapv (comp first :pg/sql)
        (:plan/steps (grafir/explain schema query {:ctx ctx}))))

(def statements
  (sql "{ teams(filter: {name: \"a%\"}, sort: {by: \"name\"}) { name players { name } } }" ctx))

(run! println statements)
(assert (= 2 (count statements)))
(assert (re-find #"CROSS JOIN LATERAL" (second statements)))
```

The first statement reads the teams. The second reads the players of every team at once and applies the limit of five to each team, so the number of statements depends on the query depth and not on the number of rows.

## Restrict rows

`:pg/row-authz` becomes a `WHERE` predicate. A rule on a field narrows the rule of its target type: `Team.players` returns rows that belong to the tenant and are active.

```clojure
(assert (re-find #"\"tenant_id\" = \?.*\"active\" = \?" (second statements)))
```

A rule fails closed when the request lacks a value it needs. Without a tenant, the predicate is constant and matches no row.

```clojure
(assert (re-find #"FALSE" (first (sql "{ teams { name } }" {}))))
```

Negation keeps that guarantee: `[:not [:= :tenant_id :ctx/tenant]]` also matches no row without a tenant. Use `[:is-null column]` in a rule to match NULL on purpose.

## Protect columns that clients can search

A filter or sort over a column reveals its value through the rows it returns. grafir rejects both during planning while the column's `:auth` rule does not allow the request.

```clojure
(defn error-message [query ctx]
  (get-in (grafir/execute schema query {:ctx ctx}) [:errors 0 :message]))

(assert (= "Cannot sort on masked column: :budget"
           (error-message "{ teams(sort: {by: \"budget\"}) { name } }" ctx)))

(def finance (assoc ctx :roles #{:finance}))
(assert (= 1 (count (sql "{ teams(sort: {by: \"budget\"}) { name } }" finance))))
```

Set `:pg/allow-filter-when-unauthorized? true` on the field when that disclosure is acceptable. The option does not apply to `:on-deny :mask` fields, cursor pagination, or sorted connections.

## Filter NULL values

| Filter | SQL | Rows with NULL |
|---|---|---|
| `:=` with a value | `col = ?` | excluded |
| `:=` with `null` | constant false | excluded |
| `:!=` with a value | `col IS DISTINCT FROM ?` | included |
| `:is-null` with `true` | `col IS NULL` | only these |

```clojure
(assert (re-find #"\"budget\" IS NULL"
                 (first (sql "{ teams(filter: {unfunded: true}) { name } }" finance))))
```

The same rules apply to arguments mapped with `:pg/args`.

## Connect a database

Pass a `javax.sql.DataSource` to the adapter. Plans and SQL stay the same.

```text
(pg/adapter {:pg/datasource datasource
             :pg/consistent-read? true})
```

`:pg/consistent-read? true` runs the statements of one query in a single read-only snapshot. A mutation resolver hands its open transaction to the selection set by returning `:grafir/ctx-updates {:pg/tx tx}`, and `:timeout-ms` limits each statement.

[Architecture](architecture.md#postgresql-adapter-modulesgrafir-pg) lists every schema key, pagination mode, type, and error. [PostgreSQL batch reads](postgres-optimization.md) explains the generated SQL for connections.
