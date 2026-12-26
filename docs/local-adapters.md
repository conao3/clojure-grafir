# SQLite and DynamoDB test fixtures

The repository's `:test` alias includes both modules. Run their tests with
`clojure -M:test --focus grafir-sqlite --focus grafir-ddb`. Applications can
use either module as a `:local/root` dependency.

## SQLite

Use `modules/grafir-sqlite` with an existing table. The application owns the
connection, migrations and transaction boundaries. Keep one connection open
for the lifetime of an in-memory database. Use `(sqlite/open "items.db")`
to persist data to a file.

```clojure
(require '[grafir.core :as grafir]
         '[grafir.sqlite.core :as sqlite])

(def item
  {:kind :object :sqlite/table "items"
   :fields {:id {:type :Int} :label {:type :String}}})

(def schema
  (grafir/compile-schema
    {:adapters {:sqlite sqlite/adapter}
     :types {:Item item
             :Query {:fields {:items {:type [:list :Item] :max 25
                                      :adapter :sqlite
                                      :args {:label {:type :String}
                                             :limit {:type :Int}
                                             :offset {:type :Int}}}}}
             :Mutation {:fields {:create {:type :Item
                                          :auth [:role :editor]
                                          :args {:label {:type [:non-null :String]}}
                                          :resolve (sqlite/mutation :insert item)}}}}}))

(with-open [db (sqlite/open)]
  (with-open [stmt (.createStatement db)]
    (.execute stmt "CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT)"))
  (let [opts {:ctx {:sqlite/connection db :roles #{:editor}}}]
    (grafir/execute schema "mutation {create(label:\"tea\"){id}}" opts)
    (grafir/execute schema "{items(label:\"tea\" limit:5){id label}}" opts)))
```

Map each stored field to a same-named column. Use a unique non-null `id`
primary key and built-in scalar types. Boolean columns store 0 or 1.
Fields with resolvers are excluded from the projection. The adapter handles
root Query fields. Declare equality filters as arguments with matching column
names and types. An explicit null matches SQL NULL. Lists use ascending
`id` order, a nonnegative offset and a limit capped by the schema maximum.
Masked columns cannot serve as filters or ordering keys. Inspect
`:sqlite/sql` on the corresponding step in `:plan/steps` from `grafir/explain`.

Mutation arguments define the writable columns. Use `:insert`, `:update` or
`:delete` with the raw object definition. Updates require an id and at least
one changed field. Deletes take only an id. Each statement returns the
affected row or nil for a missing record. Apply authorization on the mutation
and enforce any row ownership rules in application code.

## DynamoDB mock client

Use `modules/grafir-ddb` as a test dependency. Inject the resulting function
into a test resolver or fixture. A transport takes an AWS operation name and a
string-keyed request map and returns a string-keyed response map. Each fixture
can own its mock state without opening a socket or starting a process.

```clojure
(require '[grafir.ddb.mock :as mock])

(def invoke
  (mock/client {:transport (fn [operation _request]
                             (case operation
                               "ListTables" {"TableNames" ["items"]}))}))
(invoke "ListTables" {})
```

For an already running loopback mock, use
`(mock/client {:endpoint "http://127.0.0.1:5000/"})`. This sends unsigned
DynamoDB JSON 1.0 requests with a five-second timeout. Non-success responses
throw an exception carrying the operation, status and response body.
