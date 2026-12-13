# Schema generics and typed business errors

Grafir supports generic type expressions inside the `:type` of an EDN output field and expands them into concrete GraphQL objects and unions at schema compilation time. Operations, introspection, and SDL export see standard GraphQL types, so clients can use ordinary inline fragments and code generators.

| EDN expression | Generated GraphQL type | Fields or members |
| --- | --- | --- |
| `[:edge :User]` | `UserEdge` | `node: User!`, `cursor: String!` |
| `[:connection :User]` | `UserConnection` | `edges: [UserEdge!]!`, `pageInfo: PageInfo!` |
| `[:page :User]` | `UserPage` | `items: [User!]!`, `totalCount: Int!` |
| `[:result :User [:Conflict :Invalid]]` | `UserOrConflictOrInvalidResult` | Union of `User`, `Conflict`, and `Invalid` |

`PageInfo` defines `hasNextPage: Boolean!`, `hasPreviousPage: Boolean!`, `startCursor: String`, and `endCursor: String`. Your resolver supplies the data, cursors, and counts, and the schema's `:default-list-max` bounds the generated `edges` and `items` lists.

Generic arguments must refer to declared object types. A `:result` expression needs at least one error type, and all union members must be distinct. Grafir names a `:result` union by placing the success type first, appending the error types sorted in A-Z order joined by `Or`, and ending with `Result`. Repeated instantiations share one concrete type (and any generated dependencies), while a name collision with an explicit type or a conflicting instantiation fails schema compilation. You can wrap generic expressions in `:list` and `:non-null`.

## Field-specific results

Add `:errors` to an output field whose success type is a single object to generate a union named for that field rather than its member list. A `:non-null` wrapper on the success type moves onto the generated union. Grafir capitalizes the field name and appends `Result` on root query and mutation fields, and prefixes `<ParentType>_` on nested types (adding a `Type` prefix if the parent type has name `_` so the result stays out of GraphQL's reserved `__` prefix).

```clojure
(require '[grafir.core :as grafir])

(def schema
  (grafir/compile-schema
    {:types
     {:User {:fields {:id {:type [:non-null :ID]}}}
      :Conflict {:fields {:message {:type [:non-null :String]}}}
      :Query {:fields
              {:lookup {:type [:result :User [:Conflict]]
                        :resolve (fn [_ _ _] {:id "1"})}
               :users {:type [:connection :User]
                       :resolve (fn [_ _ _]
                                  {:edges [{:node {:id "1"} :cursor "c1"}]
                                   :pageInfo {:hasNextPage false :hasPreviousPage false
                                              :startCursor "c1" :endCursor "c1"}})}}}
      :Mutation {:fields
                 {:createUser {:type [:non-null :User]
                               :errors [:Conflict]
                               :auth :allow
                               :resolve (fn [_ _ _]
                                          (grafir/business-error
                                            :Conflict {:message "User already exists"}))}}}}}))

(assert (= {:data {:lookup {:__typename "User" :id "1"}
                   :users {:edges [{:node {:id "1"} :cursor "c1"}]
                           :pageInfo {:hasNextPage false}}}}
           (grafir/execute schema "{ lookup { __typename ... on User { id } }
                                     users { edges { node { id } cursor } pageInfo { hasNextPage } } }")))

(assert (= {:data {:createUser {:__typename "Conflict" :message "User already exists"}}}
           (grafir/execute schema "mutation {
                                     createUser { __typename ... on Conflict { message } }
                                   }")))
```

Return a plain map for a successful outcome, or call `grafir/business-error` with a declared error type keyword and payload map. Grafir resolves selected business-error fields inside `data`. Returning an undeclared error type produces a masked execution error at the field's GraphQL path, and unexpected exceptions follow standard execution error handling.

## Transaction rollback

Pass `{:rollback? true}` as the third argument to `grafir/business-error` in a root mutation resolver when a rejected command must undo its database changes. With `:wrap-mutation`, Grafir resolves the error's selected fields inside the open transaction, then throws a rollback signal through your wrapper. Let that signal propagate so the transaction rolls back; Grafir catches it outside the wrapper and returns the shaped typed error as `data` if its selection succeeded. Without `:wrap-mutation`, Grafir still returns the typed error, while any writes committed by the resolver remain in place.

```clojure
(defn duplicate-user
  [_ctx _args _parent]
  (grafir/business-error
    :Conflict {:message "User already exists"} {:rollback? true}))
```
